package org.libdbm.compress.zstd.internal;

import static org.libdbm.compress.internal.Views.LONG;

import org.libdbm.compress.internal.Malformed;
import org.libdbm.compress.internal.Matches;

/**
 * Decodes and executes the sequences section of a compressed block (RFC 8878 section 3.1.1.3.2): the three coding
 * tables (predefined, RLE, FSE or repeated), the interleaved FSE states, and repeat offsets, which persist across the
 * blocks of a frame.
 */
final class Sequences {

    static final int[] LL_BASE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32,
        40, 48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};
    static final int[] LL_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8,
        9, 10, 11, 12, 13, 14, 15, 16};
    static final int[] ML_BASE = {3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25,
        26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051,
        4099, 8195, 16387, 32771, 65539};
    static final int[] ML_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    static final int[] OF_BASE = {0, 1, 1, 5, 13, 29, 61, 125, 253, 509, 1021, 2045, 4093, 8189, 16381, 32765, 65533,
        131069, 262141, 524285, 1048573, 2097149, 4194301, 8388605, 16777213, 33554429, 67108861, 134217725,
        268435453, 536870909, 1073741821, 2147483645};
    static final int[] OF_BITS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22,
        23, 24, 25, 26, 27, 28, 29, 30, 31};
    static final int[] LL_NORM = {4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1,
        1, 1, 1, 1, -1, -1, -1, -1};
    static final int[] ML_NORM = {1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1};
    static final int[] OF_NORM = {1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1,
        -1, -1};

    private static final Table LL_DEFAULT = predefined(LL_NORM, 6, LL_BASE, LL_BITS);
    private static final Table ML_DEFAULT = predefined(ML_NORM, 6, ML_BASE, ML_BITS);
    private static final Table OF_DEFAULT = predefined(OF_NORM, 5, OF_BASE, OF_BITS);

    /** A sequence coding table: per state, the code's base and extra bits, and the next state's bits and baseline. */
    static final class Table {

        final int[] symbols = new int[512];
        final int[] bases = new int[512];
        final int[] extras = new int[512];
        final int[] widths = new int[512];
        final int[] nexts = new int[512];
        int log;

        void fill(final FSE fse, final int[] base, final int[] bits) {
            log = fse.log;
            final var size = 1 << log;
            for (var state = 0; state < size; state++) {
                final var symbol = fse.symbols[state];
                symbols[state] = symbol;
                bases[state] = base[symbol];
                extras[state] = bits[symbol];
                widths[state] = fse.bits[state];
                nexts[state] = fse.baselines[state];
            }
        }

        void single(final int symbol, final int[] base, final int[] bits) {
            log = 0;
            symbols[0] = symbol;
            bases[0] = base[symbol];
            extras[0] = bits[symbol];
            widths[0] = 0;
            nexts[0] = 0;
        }
    }

    private static Table predefined(final int[] norm, final int log, final int[] base, final int[] bits) {
        final var fse = new FSE(log, norm.length);
        fse.build(norm, norm.length, log);
        final var table = new Table();
        table.fill(fse, base, bits);
        return table;
    }

    private final FSE fse = new FSE(9, 53);
    private final int[] counts = new int[53];
    private final Table literalFse = new Table();
    private final Table offsetFse = new Table();
    private final Table matchFse = new Table();
    private final Table literalRle = new Table();
    private final Table offsetRle = new Table();
    private final Table matchRle = new Table();
    private final BitReader reader = new BitReader();
    private Table literalCache;
    private Table offsetCache;
    private Table matchCache;
    private int rep0;
    private int rep1;
    private int rep2;
    private int next;

    /** Starts a frame: no cached tables, and the initial repeat offsets 1, 4 and 8. */
    void reset() {
        reset(1, 4, 8);
    }

    /**
     * Starts decoding with no cached tables and the given repeat offsets, as the encoder's validation does mid-frame.
     *
     * @param first rep0
     * @param second rep1
     * @param third rep2
     */
    void reset(final int first, final int second, final int third) {
        literalCache = null;
        offsetCache = null;
        matchCache = null;
        rep0 = first;
        rep1 = second;
        rep2 = third;
    }

    /**
     * Decodes the sequences section at {@code data[offset, end)} and writes the block's output at
     * {@code output[position]}: literals from {@code literals} interleaved with matches.
     *
     * @param data the input
     * @param offset the first byte of the sequences section
     * @param end the end of the block
     * @param literals the decoded literals
     * @param output the frame's output
     * @param floor the frame's first output byte, the earliest a match may copy from
     * @param position where this block's output starts
     * @param stop the end of this block's output: the block maximum
     * @param limit the end of the output capacity
     * @param window the frame's window, which bounds match offsets
     * @return the end of this block's output
     */
    int execute(final byte[] data, final int offset, final int end, final Literals literals, final byte[] output,
            final int floor, final int position, final int stop, final int limit, final long window) {
        if (offset >= end) {
            throw Malformed.format("missing Number_of_Sequences");
        }
        var ip = offset;
        final var first = data[ip++] & 0xFF;
        final int count;
        if (first < 128) {
            count = first;
        } else if (first < 255) {
            if (ip >= end) {
                throw Malformed.format("incomplete sequence count header");
            }
            count = ((first - 128) << 8) + (data[ip++] & 0xFF);
        } else {
            if (ip + 2 > end) {
                throw Malformed.format("incomplete sequence count header");
            }
            count = (data[ip] & 0xFF) + ((data[ip + 1] & 0xFF) << 8) + 0x7F00;
            ip += 2;
        }
        if (count == 0) {
            if (ip != end) {
                throw Malformed.format("bytes after a zero sequence count");
            }
            return append(literals, literals.start, literals.length, output, position, stop, limit);
        }
        if (ip >= end) {
            throw Malformed.format("missing sequence compression modes");
        }
        final var modes = data[ip++] & 0xFF;
        if ((modes & 0x03) != 0) {
            throw Malformed.format("sequence compression modes reserved bits set");
        }
        final var lengths = table(data, ip, end, modes >> 6, literalCache, LL_DEFAULT, literalFse, literalRle,
                LL_BASE, LL_BITS, 35, 9, "literal length");
        ip = next;
        if (modes >> 6 != 3) {
            literalCache = lengths;
        }
        final var offsets = table(data, ip, end, (modes >> 4) & 3, offsetCache, OF_DEFAULT, offsetFse, offsetRle,
                OF_BASE, OF_BITS, 31, 8, "offset");
        ip = next;
        if (((modes >> 4) & 3) != 3) {
            offsetCache = offsets;
        }
        final var matches = table(data, ip, end, (modes >> 2) & 3, matchCache, ML_DEFAULT, matchFse, matchRle,
                ML_BASE, ML_BITS, 52, 9, "match length");
        ip = next;
        if (((modes >> 2) & 3) != 3) {
            matchCache = matches;
        }
        return sequences(data, ip, end, count, lengths, offsets, matches, literals, output, floor, position, stop,
                limit, window);
    }

    private Table table(final byte[] data, final int offset, final int end, final int mode, final Table cache,
            final Table defaults, final Table built, final Table repeated, final int[] base, final int[] bits,
            final int highest, final int most, final String name) {
        switch (mode) {
            case 0 -> {
                next = offset;
                return defaults;
            }
            case 1 -> {
                if (offset >= end) {
                    throw Malformed.format("RLE sequence table missing symbol byte");
                }
                final var symbol = data[offset] & 0xFF;
                if (symbol > highest) {
                    throw Malformed.format("RLE sequence symbol " + symbol + " exceeds max " + highest);
                }
                repeated.single(symbol, base, bits);
                next = offset + 1;
                return repeated;
            }
            case 2 -> {
                final var packed = FSE.counts(data, offset, end, counts, highest, most);
                fse.build(counts, highest + 1, (int) (packed & 0xFF));
                built.fill(fse, base, bits);
                next = (int) (packed >>> 8);
                return built;
            }
            default -> {
                if (cache == null) {
                    throw Malformed.format("repeat sequence table requested but none cached");
                }
                next = offset;
                return cache;
            }
        }
    }

    private int sequences(final byte[] data, final int start, final int end, final int count, final Table lengths,
            final Table offsets, final Table matches, final Literals literals, final byte[] output, final int floor,
            final int position, final int stop, final int limit, final long window) {
        reader.reset(data, start, end);
        var ll = lengths.log == 0 ? 0 : reader.read(lengths.log);
        var of = offsets.log == 0 ? 0 : reader.read(offsets.log);
        var ml = matches.log == 0 ? 0 : reader.read(matches.log);
        // The bit state lives in locals; the reload is BitReader.load's common branch, and the rest goes to it.
        var bits = reader.bits();
        var consumed = reader.consumed();
        var current = reader.current();
        final var floor8 = reader.start() + 8;
        final var source = literals.bytes;
        var literal = literals.start;
        final var available = literals.start + literals.length;
        var op = position;
        final var last = count - 1;
        for (var index = 0; index < count; index++) {
            if (consumed <= 64 && current >= floor8) {
                current -= consumed >>> 3;
                consumed &= 7;
                bits = (long) LONG.get(data, current);
            } else {
                reader.set(current, consumed, bits);
                reader.load();
                if (reader.overflow()) {
                    throw Malformed.format("bitstream overflow at sequence " + index + " of " + count);
                }
                bits = reader.bits();
                consumed = reader.consumed();
                current = reader.current();
            }
            final var code = offsets.symbols[of];
            final var spare = offsets.extras[of];
            final var value = offsets.bases[of] + peek(bits, consumed, spare);
            consumed += spare;
            if (consumed <= 64 && current >= floor8) {
                current -= consumed >>> 3;
                consumed &= 7;
                bits = (long) LONG.get(data, current);
            } else {
                reader.set(current, consumed, bits);
                reader.load();
                bits = reader.bits();
                consumed = reader.consumed();
                current = reader.current();
            }
            final var more = matches.extras[ml];
            final var match = matches.bases[ml] + peek(bits, consumed, more);
            consumed += more;
            final var extra = lengths.extras[ll];
            final var run = lengths.bases[ll] + peek(bits, consumed, extra);
            consumed += extra;
            if (index < last) {
                if (consumed <= 64 && current >= floor8) {
                    current -= consumed >>> 3;
                    consumed &= 7;
                    bits = (long) LONG.get(data, current);
                } else {
                    reader.set(current, consumed, bits);
                    reader.load();
                    bits = reader.bits();
                    consumed = reader.consumed();
                    current = reader.current();
                }
                final var lw = lengths.widths[ll];
                ll = lengths.nexts[ll] + peek(bits, consumed, lw);
                consumed += lw;
                final var mw = matches.widths[ml];
                ml = matches.nexts[ml] + peek(bits, consumed, mw);
                consumed += mw;
                final var ow = offsets.widths[of];
                of = offsets.nexts[of] + peek(bits, consumed, ow);
                consumed += ow;
            }
            if (run > 0) {
                if (run > available - literal) {
                    throw Malformed.format("sequence needs " + run + " literals but only " + (available - literal)
                            + " remain");
                }
                op = append(literals, literal, run, output, op, stop, limit);
                literal += run;
            }
            // Every match length is at least 3 (the smallest base), so each sequence has a match.
            var repeat = code == 0 ? 0 : code == 1 ? value : 4;
            if (code <= 1 && run == 0) {
                repeat++;
            }
            final int distance;
            if (repeat <= 3) {
                final var chosen = switch (repeat) {
                    case 0 -> rep0;
                    case 1 -> rep1;
                    case 2 -> rep2;
                    default -> rep0 - 1;
                };
                if (chosen == 0) {
                    throw Malformed.format("repeat offset resolves to 0");
                }
                if (repeat == 1) {
                    rep1 = rep0;
                    rep0 = chosen;
                } else if (repeat >= 2) {
                    rep2 = rep1;
                    rep1 = rep0;
                    rep0 = chosen;
                }
                distance = chosen;
            } else {
                rep2 = rep1;
                rep1 = rep0;
                rep0 = value;
                distance = value;
            }
            if (window >= 0 && distance > window) {
                throw Malformed.format("match offset " + distance + " exceeds window size " + window);
            }
            if (distance > op - floor || distance < 0) {
                throw Malformed.format("match offset " + distance + " exceeds available " + (op - floor));
            }
            op = copy(output, op, distance, match, stop, limit);
        }
        reader.set(current, consumed, bits);
        reader.finish();
        if (literal < available) {
            op = append(literals, literal, available - literal, output, op, stop, limit);
        }
        return op;
    }

    /** {@link BitReader#peek(int)} over a caller's locals: the next {@code count} bits, 0 once the window is spent. */
    private static int peek(final long bits, final int consumed, final int count) {
        return consumed >= 64 ? 0 : (int) ((bits << consumed) >>> 1 >>> (63 - count));
    }

    private static void room(final int op, final int size, final int stop, final int limit) {
        if (size > stop - op) {
            throw Malformed.format("regenerated block exceeds maximum block size");
        }
        if (size > limit - op) {
            // The frame reader names the configured limit.
            throw Malformed.limit(limit);
        }
    }

    private static int append(final Literals literals, final int from, final int size, final byte[] output,
            final int op, final int stop, final int limit) {
        room(op, size, stop, limit);
        final var bytes = literals.bytes;
        if (size <= 16 && limit - op >= 16 && from + 16 <= bytes.length) {
            LONG.set(output, op, (long) LONG.get(bytes, from));
            LONG.set(output, op + 8, (long) LONG.get(bytes, from + 8));
        } else {
            System.arraycopy(bytes, from, output, op, size);
        }
        return op + size;
    }

    private static int copy(final byte[] output, final int op, final int distance, final int length, final int stop,
            final int limit) {
        room(op, length, stop, limit);
        return Matches.copy(output, op, distance, length, limit);
    }
}
