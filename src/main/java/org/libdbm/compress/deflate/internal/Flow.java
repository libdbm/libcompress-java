package org.libdbm.compress.deflate.internal;

import static org.libdbm.compress.internal.Views.LONG;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import org.libdbm.compress.internal.DecodingStream;
import org.libdbm.compress.internal.Malformed;
import org.libdbm.compress.internal.Matches;

/**
 * A DEFLATE decoder over an {@link InputStream}, for GZIP streams: it reads input as it needs it, blocking on the
 * source, and decodes into a window that keeps the last 32KB of output, pausing between symbols when the window
 * fills. It accepts exactly the streams {@link Inflater} accepts. Bytes after a byte boundary (stored blocks, the
 * member trailer and the next header) are read through {@link #octet()}, which takes them from the bit buffer first.
 */
final class Flow {

    /** The decoded bytes; {@code window[0, filled)} holds up to 32KB of history and then the new output. */
    final byte[] window = new byte[4 * LZ77.WINDOW];

    /** The end of the decoded bytes in {@link #window}. */
    int filled;

    private final InputStream source;
    private final byte[] input = new byte[65536];
    private final int[] lengths = new int[320];
    private final int[] order = new int[19];
    private final Huffman decoder = new Huffman();
    private final Huffman alphabet = new Huffman();
    private final Huffman offsets = new Huffman();
    private int next;
    private int end;
    private boolean exhausted;
    private boolean seen;
    private long hold;
    private int count;
    private int extra;
    private long total;
    private boolean last;
    private int mode;
    private int remaining;
    private Huffman literals;
    private Huffman distances;

    /**
     * A decoder reading {@code source}.
     *
     * @param source the compressed bytes
     */
    Flow(final InputStream source) {
        this.source = source;
    }

    /** Starts a new DEFLATE stream (the next member's body). */
    void start() {
        mode = 0;
        last = false;
        total = 0;
    }

    /**
     * Whether any input byte was read.
     *
     * @return whether the source was not empty
     */
    boolean seen() {
        return seen;
    }

    /**
     * Decodes until the window has room for less than a whole match or the stream ends, after sliding the window so
     * at most 32KB of history precedes the new output. The new bytes are {@code window[from, filled)}, where
     * {@code from} is {@link #filled} on return from {@link #slide()}.
     *
     * @return whether the final block ended
     * @throws IOException if the source fails
     * @throws Malformed for a malformed or truncated stream
     */
    boolean inflate() throws IOException {
        while (filled <= window.length - 258) {
            switch (mode) {
                case 0 -> {
                    if (last) {
                        return true;
                    }
                    last = bits(1) == 1;
                    final var type = bits(2);
                    switch (type) {
                        case 0 -> {
                            align();
                            final var length = octet() | octet() << 8;
                            final var complement = octet() | octet() << 8;
                            if ((length ^ complement) != 0xFFFF) {
                                throw Malformed.format("stored block length mismatch");
                            }
                            remaining = length;
                            mode = 1;
                        }
                        case 1 -> {
                            literals = Huffman.LITERALS;
                            distances = Huffman.DISTANCES;
                            mode = 2;
                        }
                        case 2 -> {
                            dynamic();
                            mode = 2;
                        }
                        default -> throw Malformed.format("invalid block type: " + type);
                    }
                }
                case 1 -> {
                    while (remaining > 0 && filled < window.length) {
                        if (count - extra >= 8) {
                            window[filled++] = (byte) octet();
                            total++;
                            remaining--;
                        } else {
                            if (next == end && !fetch()) {
                                throw Malformed.format("unexpected end of GZIP stream");
                            }
                            final var chunk = Math.min(Math.min(remaining, window.length - filled), end - next);
                            System.arraycopy(input, next, window, filled, chunk);
                            next += chunk;
                            filled += chunk;
                            total += chunk;
                            remaining -= chunk;
                        }
                    }
                    if (remaining == 0) {
                        mode = 0;
                    }
                }
                default -> {
                    if (codes()) {
                        mode = 0;
                    }
                }
            }
        }
        return mode == 0 && last;
    }

    /** Moves all but the last 32KB of the window to make room, keeping the history matches may reach. */
    void slide() {
        if (filled > 2 * LZ77.WINDOW) {
            final var keep = LZ77.WINDOW;
            System.arraycopy(window, filled - keep, window, 0, keep);
            filled = keep;
        }
    }

    /**
     * The next whole byte, from the bit buffer once it is byte-aligned, then from the input.
     *
     * @return the byte
     * @throws IOException if the source fails
     * @throws Malformed if the input ends
     */
    int octet() throws IOException {
        if (count - extra >= 8) {
            final var value = (int) (hold & 0xFF);
            hold >>>= 8;
            count -= 8;
            return value;
        }
        if (next == end && !fetch()) {
            throw Malformed.format("unexpected end of GZIP stream");
        }
        return input[next++] & 0xFF;
    }

    /**
     * Whether the source holds another byte, without consuming it: the start of another member.
     *
     * @return whether more input follows
     * @throws IOException if the source fails
     */
    boolean more() throws IOException {
        return count - extra >= 8 || next < end || fetch();
    }

    /** Drops the bits up to the next byte boundary. */
    void align() {
        final var drop = (count - extra) & 7;
        hold >>>= drop;
        count -= drop;
    }

    private boolean fetch() throws IOException {
        if (exhausted) {
            return false;
        }
        var read = source.read(input, 0, input.length);
        for (var stalls = 1; read == 0; stalls++) {
            if (stalls == DecodingStream.STALLS) {
                throw new IOException("source returned no bytes " + stalls + " times in a row");
            }
            read = source.read(input, 0, input.length);
        }
        if (read < 0) {
            exhausted = true;
            return false;
        }
        seen = true;
        next = 0;
        end = read;
        return true;
    }

    private void refill() throws IOException {
        if (next + 8 <= end) {
            hold |= (long) LONG.get(input, next) << count;
            final var bytes = (63 - count) >>> 3;
            next += bytes;
            count += bytes << 3;
            // Clears the loaded bits past the bytes taken: octet() and stored blocks read the input directly once
            // the bit buffer is empty, so nothing may be held above count.
            hold &= -1L >>> (64 - count);
            return;
        }
        while (count <= 56) {
            if (next == end && !fetch()) {
                // Past the end: the missing bits are zeros, counted in extra so an overrun shows as count < extra.
                extra += 64 - count;
                count = 64;
                return;
            }
            hold |= (long) (input[next++] & 0xFF) << count;
            count += 8;
        }
    }

    private int bits(final int need) throws IOException {
        if (count < need) {
            refill();
        }
        if (count - extra < need) {
            throw Malformed.format("unexpected end of DEFLATE stream");
        }
        final var value = (int) (hold & ((1L << need) - 1));
        hold >>>= need;
        count -= need;
        return value;
    }

    private int symbol(final Huffman huffman) throws IOException {
        if (count < 15) {
            refill();
        }
        var entry = huffman.table[(int) (hold & ((1L << huffman.root) - 1))];
        if ((entry & Huffman.SUBTABLE) != 0) {
            entry = huffman.table[(entry >>> 16)
                    + (int) ((hold >>> huffman.root) & ((1L << ((entry >>> 4) & 0xF)) - 1))];
        }
        final var used = entry & 0xF;
        if (used == 0) {
            throw Malformed.format("invalid Huffman code");
        }
        if (used > count - extra) {
            throw Malformed.format("unexpected end of DEFLATE stream");
        }
        hold >>>= used;
        count -= used;
        return entry;
    }

    private void dynamic() throws IOException {
        final var literal = bits(5) + 257;
        final var distance = bits(5) + 1;
        final var codes = bits(4) + 4;
        if (literal > 286 || distance > 30) {
            // RFC 1951 allows 286 literal and length codes; 31 and 32 distance codes are unused, and zlib rejects
            // them too.
            throw Malformed.format("too many length or distance symbols");
        }
        Arrays.fill(order, 0);
        for (var i = 0; i < codes; i++) {
            order[Inflater.ORDER[i]] = bits(3);
        }
        decoder.rebuild(order, 0, 19, false, Huffman.PLAIN);
        final var size = literal + distance;
        var at = 0;
        while (at < size) {
            final var symbol = symbol(decoder) >>> 16;
            if (symbol < 16) {
                lengths[at++] = symbol;
                continue;
            }
            final int value;
            final int repeat;
            if (symbol == 16) {
                if (at == 0) {
                    throw Malformed.format("invalid repeat code at start");
                }
                value = lengths[at - 1];
                repeat = bits(2) + 3;
            } else if (symbol == 17) {
                value = 0;
                repeat = bits(3) + 3;
            } else {
                // 18: the code-length alphabet has 19 symbols.
                value = 0;
                repeat = bits(7) + 11;
            }
            if (repeat > size - at) {
                throw Malformed.format("run-length code overruns code-length table");
            }
            Arrays.fill(lengths, at, at + repeat, value);
            at += repeat;
        }
        alphabet.rebuild(lengths, 0, literal, false, Huffman.LITERALS_KIND);
        offsets.rebuild(lengths, literal, distance, false, Huffman.DISTANCES_KIND);
        literals = alphabet;
        distances = offsets;
    }

    /** Decodes symbols until the block ends (true) or the window has room for less than a match (false). */
    private boolean codes() throws IOException {
        final var ended = symbols();
        trim();
        return ended;
    }

    private boolean symbols() throws IOException {
        while (filled <= window.length - 258) {
            if (next + 16 <= end && filled <= window.length - 258 - 32) {
                if (fast()) {
                    return true;
                }
                continue;
            }
            // Entries as Huffman describes them: a literal is negative, and a length or distance holds its base.
            final var entry = symbol(literals);
            if (entry < 0) {
                window[filled++] = (byte) (entry >>> 16);
                total++;
                continue;
            }
            if ((entry & Huffman.END) != 0) {
                return true;
            }
            if ((entry & Huffman.EXCEPTION) != 0) {
                throw Malformed.format("invalid literal/length symbol: " + (entry >>> 16));
            }
            final var length = (entry >>> 16) + bits((entry >>> 4) & 0xF);
            final var link = symbol(distances);
            if ((link & Huffman.EXCEPTION) != 0) {
                throw Malformed.format("invalid distance code: " + (link >>> 16));
            }
            final var distance = (link >>> 16) + bits((link >>> 4) & 0xF);
            if (distance > total) {
                throw Malformed.format("distance exceeds output size: distance=" + distance + ", outputLength="
                        + total);
            }
            filled = Matches.copy(window, filled, distance, length, window.length);
            total += length;
        }
        return false;
    }

    /**
     * Decodes symbols as {@link Inflater}'s fast loop does, while at least 16 input bytes and room for a 258-byte
     * match and 32 more bytes remain: the bit buffer is refilled without a branch, up to three literals are taken per
     * refill, and neither end is checked. Its loads leave copies of untaken input above {@link #count}, which
     * {@link #trim()} clears.
     *
     * @return whether the block ended
     */
    private boolean fast() {
        // refill() can leave 64 bits, but bits() and symbol() take at least one after it, so fewer are buffered here;
        // with 64, the refill below would shift by 64, which Java takes as 0.
        assert count < 64 : count;
        final var table = literals.table;
        final var root = literals.root;
        final var near = distances.table;
        final var reach = distances.root;
        final var safe = end - 16;
        final var room = window.length - 258 - 32;
        // The output before window[0]: a distance may reach back to the start of the stream, base + op bytes.
        final var base = total - filled;
        var op = filled;
        while (next <= safe && op <= room) {
            // Here extra is 0: it is set only once the source is exhausted, and then next == end.
            hold |= (long) LONG.get(input, next) << count;
            next += (63 - count) >>> 3;
            count |= 56;
            var entry = Inflater.lookup(table, root, hold);
            if (entry < 0) {
                var used = entry & 0xF;
                hold >>>= used;
                count -= used;
                window[op++] = (byte) (entry >>> 16);
                entry = Inflater.lookup(table, root, hold);
                if (entry < 0) {
                    used = entry & 0xF;
                    hold >>>= used;
                    count -= used;
                    window[op++] = (byte) (entry >>> 16);
                    entry = Inflater.lookup(table, root, hold);
                    if (entry < 0) {
                        used = entry & 0xF;
                        hold >>>= used;
                        count -= used;
                        window[op++] = (byte) (entry >>> 16);
                        continue;
                    }
                }
                if (count < 48) {
                    // The refill adds bits above count only, so the bits entry was looked up from are unchanged.
                    hold |= (long) LONG.get(input, next) << count;
                    next += (63 - count) >>> 3;
                    count |= 56;
                }
            }
            if ((entry & Huffman.EXCEPTION) != 0) {
                if ((entry & Huffman.END) != 0) {
                    final var used = entry & 0xF;
                    hold >>>= used;
                    count -= used;
                    total = base + op;
                    filled = op;
                    return true;
                }
                throw Inflater.invalid(entry);
            }
            final var length = value(entry);
            final var link = Inflater.lookup(near, reach, hold);
            if ((link & Huffman.EXCEPTION) != 0) {
                throw Inflater.far(link);
            }
            final var distance = value(link);
            if (distance > base + op) {
                throw Malformed.format("distance exceeds output size: distance=" + distance + ", outputLength="
                        + (base + op));
            }
            op = Matches.copy(window, op, distance, length, window.length);
        }
        total = base + op;
        filled = op;
        return false;
    }

    /** Takes the code and extra bits of a length or distance {@code entry} and returns its value. */
    private int value(final int entry) {
        final var used = entry & 0xF;
        final var more = (entry >>> 4) & 0xF;
        final var value = (entry >>> 16) + (int) ((hold >>> used) & ((1L << more) - 1));
        hold >>>= used + more;
        count -= used + more;
        return value;
    }

    /** Clears the bits above {@link #count}, so input read directly once the bit buffer is empty is not read twice. */
    private void trim() {
        hold = count == 0 ? 0 : hold & (-1L >>> (64 - count));
    }
}
