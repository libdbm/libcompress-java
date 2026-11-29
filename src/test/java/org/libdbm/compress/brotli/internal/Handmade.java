package org.libdbm.compress.brotli.internal;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Writers for hand-built Brotli streams (RFC 7932). They reach format features the reference encoder rarely or never
 * produces.
 */
final class Handmade {

    private Handmade() {
    }

    /** A least significant bit first writer. */
    static final class Bits {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private long hold;
        private int count;

        /** Writes the low {@code width} bits of {@code value}. */
        Bits put(final long value, final int width) {
            for (var i = 0; i < width; i++) {
                hold |= ((value >>> i) & 1) << count;
                if (++count == 8) {
                    bytes.write((int) hold);
                    hold = 0;
                    count = 0;
                }
            }
            return this;
        }

        /** The bytes written, the last one padded with zero bits. */
        byte[] finish() {
            final var output = new ByteArrayOutputStream();
            output.writeBytes(bytes.toByteArray());
            if (count > 0) {
                output.write((int) hold);
            }
            return output.toByteArray();
        }

        /** A reader of the bytes written. */
        BitReader reader() {
            final var data = finish();
            return new BitReader(data, 0, data.length);
        }
    }

    /** The code-length code symbol order (section 3.5). */
    private static final int[] ORDER = {1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    /** The fixed code for code-length code lengths 0-5, as bits and width, least significant bit first. */
    private static final int[][] LENGTH_CODES = {{0, 2}, {7, 4}, {3, 3}, {2, 2}, {1, 2}, {15, 4}};

    /** The canonical codes for {@code lengths} (section 3.2), bit-reversed so they are written LSB first. */
    static int[] canonical(final int[] lengths) {
        final var counts = new int[16];
        for (final var length : lengths) {
            if (length > 0) {
                counts[length]++;
            }
        }
        final var next = new int[16];
        var code = 0;
        for (var bits = 1; bits < 16; bits++) {
            next[bits] = code;
            code = (code + counts[bits]) << 1;
        }
        final var codes = new int[lengths.length];
        for (var i = 0; i < lengths.length; i++) {
            if (lengths[i] != 0) {
                codes[i] = Integer.reverse(next[lengths[i]]++) >>> (32 - lengths[i]);
            }
        }
        return codes;
    }

    /**
     * Writes a complex prefix code: HSKIP {@code skip}, the code-length code {@code lengthLengths} (indexed by
     * code-length symbol 0-17), then {@code symbols} as pairs of a code-length symbol and its extra bits.
     */
    static void complex(final Bits writer, final int[] lengthLengths, final List<int[]> symbols, final int skip) {
        writer.put(skip, 2);
        var space = 32;
        var used = 0;
        for (var i = skip; i < ORDER.length; i++) {
            final var length = lengthLengths[ORDER[i]];
            writer.put(LENGTH_CODES[length][0], LENGTH_CODES[length][1]);
            if (length != 0) {
                space -= 32 >> length;
                used++;
                if (space <= 0) {
                    break;
                }
            }
        }
        final var codes = canonical(lengthLengths);
        for (final var pair : symbols) {
            final var symbol = pair[0];
            writer.put(codes[symbol], used == 1 ? 0 : lengthLengths[symbol]);
            if (symbol == 16) {
                writer.put(pair[1], 2);
            }
            if (symbol == 17) {
                writer.put(pair[1], 3);
            }
        }
    }

    /**
     * Writes {@code lengths} as a complex prefix code with code-length symbols 0-15 only, each 4 bits long, stopping
     * where the decoder stops: once the code space is used up.
     */
    static void lengths(final Bits writer, final int[] lengths) {
        final var lengthLengths = new int[18];
        Arrays.fill(lengthLengths, 0, 16, 4);
        final var symbols = new ArrayList<int[]>();
        var space = 1 << 15;
        for (final var length : lengths) {
            if (space <= 0) {
                break;
            }
            symbols.add(new int[] {length, 0});
            if (length != 0) {
                space -= (1 << 15) >> length;
            }
        }
        complex(writer, lengthLengths, symbols, 0);
    }

    /** Writes {@code symbols} with the canonical code for {@code lengths}. */
    static void symbols(final Bits writer, final int[] lengths, final int... symbols) {
        final var codes = canonical(lengths);
        for (final var symbol : symbols) {
            writer.put(codes[symbol], lengths[symbol]);
        }
    }

    /** The code lengths of a complete code over {@code size} symbols, all within one bit of the same length. */
    static int[] flat(final int size) {
        final var bits = 32 - Integer.numberOfLeadingZeros(size - 1);
        final var fewer = (1 << bits) - size;
        final var lengths = new int[size];
        for (var i = 0; i < size; i++) {
            lengths[i] = i < fewer ? bits - 1 : bits;
        }
        return lengths;
    }

    /** The code lengths of the simple prefix code {@link #simple} writes for {@code symbols}. */
    static int[] shape(final int alphabet, final int... symbols) {
        final var lengths = new int[alphabet];
        final int[] shape = switch (symbols.length) {
            case 1 -> new int[] {0};
            case 2 -> new int[] {1, 1};
            case 3 -> new int[] {1, 2, 2};
            default -> new int[] {2, 2, 2, 2};
        };
        for (var i = 0; i < symbols.length; i++) {
            lengths[symbols[i]] = shape[i];
        }
        return lengths;
    }

    /** Writes a simple prefix code (HSKIP 1) for 1-4 symbols; four symbols use tree-select 0 (all length 2). */
    static void simple(final Bits writer, final int alphabet, final int... symbols) {
        writer.put(1, 2).put(symbols.length - 1, 2);
        for (final var symbol : symbols) {
            writer.put(symbol, 32 - Integer.numberOfLeadingZeros(alphabet - 1));
        }
        if (symbols.length == 4) {
            writer.put(0, 1);
        }
    }

    /**
     * A command for {@link #stream}: literals to insert, then a copy of {@code copy} bytes from {@code distance} back
     * (or a dictionary word when the distance passes the bytes available). A {@code shorter} of 0-15 writes the
     * distance as that short distance code, -1 for none; {@code implicit} uses the command's implied distance code 0.
     * A copy of 0 ends the meta-block after the literals.
     *
     * @param literals the literal bytes
     * @param copy the copy length, or 0 for none
     * @param distance the distance
     * @param shorter the short distance code, or -1
     * @param implicit whether the distance is the implied last distance
     */
    record Command(int[] literals, int copy, int distance, int shorter, boolean implicit) {

        /** Literals only. */
        static Command of(final int... literals) {
            return new Command(literals, 0, 0, -1, false);
        }

        /** Literals and a copy from {@code distance}. */
        static Command copy(final int[] literals, final int copy, final int distance) {
            return new Command(literals, copy, distance, -1, false);
        }
    }

    private static int code(final int[] base, final int[] bits, final int value) {
        for (var code = base.length - 1; code >= 0; code--) {
            if (value >= base[code]) {
                if (value - base[code] >= 1 << bits[code]) {
                    break;
                }
                return code;
            }
        }
        throw new IllegalArgumentException("no length code for " + value);
    }

    /** The distance code, its extra bit count and their value for {@code distance} (section 4). */
    static int[] distance(final int distance, final int postfix, final int direct) {
        if (distance <= direct) {
            return new int[] {15 + distance, 0, 0};
        }
        final var value = distance - direct - 1;
        final var low = value & ((1 << postfix) - 1);
        final var high = (value >> postfix) + 4;
        final var bits = 30 - Integer.numberOfLeadingZeros(high);
        final var odd = (high >> bits) & 1;
        final var extra = high - ((2 + odd) << bits);
        return new int[] {16 + direct + (((2 * (bits - 1) + odd) << postfix) | low), bits, extra};
    }

    /** The bytes a dictionary word of {@code length} takes after {@code transform}. */
    static int word(final int length, final int transform) {
        final var type = Tables.TYPES[transform];
        var size = length;
        if (type >= 12) {
            size -= type - 11;
        }
        if (type >= 3 && type < 12) {
            size -= type - 2;
        }
        return Tables.PREFIXES[transform].length + Math.max(0, size) + Tables.SUFFIXES[transform].length;
    }

    /**
     * The distance of dictionary word {@code index} of {@code length} under {@code transform}, in a WBITS 16 stream.
     */
    static int reach(final int length, final int index, final int transform, final int available) {
        final var limit = Math.min(available, (1 << 16) - 16);
        return limit + 1 + (transform << Dictionary.BITS[length] | index);
    }

    private static final Map<Integer, Integer> CELLS = Map.of(0, 2, 8, 3, 8 << 8, 4, 8 << 8 | 8, 5, 16, 6, 16 << 8, 7,
            8 << 8 | 16, 8, 16 << 8 | 8, 9, 16 << 8 | 16, 10);

    private static void count(final Bits writer, final int value) {
        if (value == 1) {
            writer.put(0, 1);
            return;
        }
        final var bits = 31 - Integer.numberOfLeadingZeros(value - 1);
        writer.put(1, 1).put(bits, 3).put(value - 1 - (1 << bits), bits);
    }

    /** {@link #stream(List, int, int, int, int, int[], int[])} with flat literals and no NPOSTFIX or NDIRECT. */
    static byte[] stream(final List<Command> commands, final int size) {
        return stream(commands, size, 0, 0, 0, null, null);
    }

    /**
     * A one-meta-block stream (WBITS 16) holding {@code commands}, one block type per category, with
     * {@code postfix} and {@code direct}. Literals use a flat 256-symbol code unless {@code trees} is given: one
     * single-symbol tree per entry, selected through the 64-entry context {@code map} under context {@code mode},
     * so every literal decodes to the byte its context selects, whatever the command says.
     */
    static byte[] stream(final List<Command> commands, final int size, final int postfix, final int direct,
            final int mode, final int[] trees, final int[] map) {
        final var writer = new Bits().put(0, 1);
        writer.put(1, 1).put(0, 1);
        final var nibbles = (32 - Integer.numberOfLeadingZeros(size - 1) + 3) / 4;
        final var digits = Math.max(4, nibbles);
        writer.put(digits - 4, 2).put(size - 1, digits * 4);
        for (var i = 0; i < 3; i++) {
            writer.put(0, 1);
        }
        writer.put(postfix, 2).put(direct >> postfix, 4).put(mode, 2);
        final var count = trees == null ? 1 : trees.length;
        count(writer, count);
        if (count > 1) {
            writer.put(0, 1);
            final var all = new int[count];
            for (var i = 0; i < count; i++) {
                all[i] = i;
            }
            simple(writer, count, all);
            symbols(writer, shape(count, all), map);
            writer.put(0, 1);
        }
        count(writer, 1);
        final var literalLengths = flat(256);
        if (trees == null) {
            lengths(writer, literalLengths);
        } else {
            for (final var symbol : trees) {
                simple(writer, 256, symbol);
            }
        }
        final var commandLengths = flat(704);
        lengths(writer, commandLengths);
        final var alphabet = 16 + direct + (48 << postfix);
        final var distanceLengths = flat(alphabet);
        lengths(writer, distanceLengths);
        final var commandCodes = canonical(commandLengths);
        final var distanceCodes = canonical(distanceLengths);
        final var literalCodes = canonical(literalLengths);
        for (final var step : commands) {
            final var insert = step.literals().length;
            final var insertCode = code(Tables.INSERT_BASE, Tables.INSERT_BITS, insert);
            final var copy = Math.max(2, step.copy());
            final var copyCode = code(Tables.COPY_BASE, Tables.COPY_BITS, copy);
            final var cell = step.implicit() ? ((copyCode & ~7) == 0 ? 0 : 1)
                    : CELLS.get((insertCode & ~7) << 8 | (copyCode & ~7));
            final var symbol = cell * 64 + ((insertCode & 7) << 3) + (copyCode & 7);
            writer.put(commandCodes[symbol], commandLengths[symbol]);
            writer.put(insert - Tables.INSERT_BASE[insertCode], Tables.INSERT_BITS[insertCode]);
            writer.put(copy - Tables.COPY_BASE[copyCode], Tables.COPY_BITS[copyCode]);
            if (trees == null) {
                for (final var literal : step.literals()) {
                    writer.put(literalCodes[literal], 8);
                }
            }
            if (step.copy() == 0 || step.implicit()) {
                continue;
            }
            if (step.shorter() >= 0) {
                writer.put(distanceCodes[step.shorter()], distanceLengths[step.shorter()]);
                continue;
            }
            final var code = distance(step.distance(), postfix, direct);
            writer.put(distanceCodes[code[0]], distanceLengths[code[0]]);
            writer.put(code[2], code[1]);
        }
        return writer.finish();
    }
}
