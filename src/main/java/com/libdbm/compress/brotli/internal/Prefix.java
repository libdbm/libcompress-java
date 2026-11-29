package com.libdbm.compress.brotli.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * A canonical prefix code (RFC 7932 section 3.2) with a two-level lookup table, and the readers of the simple and
 * complex code descriptions (sections 3.4 and 3.5).
 *
 * <p>Each table entry is {@code length << 16 | symbol}. A root entry for codes longer than the root is instead
 * {@code (16 + bits) << 16 | offset}: a second-level table of {@code 1 << bits} entries at {@code offset}, indexed by
 * the bits after the root.
 */
final class Prefix {

    /** The root table width for the large alphabets (literals, commands, distances), as in the reference decoder. */
    private static final int ROOT = 8;

    /** The longest code a Brotli prefix code may have (section 3.5). */
    private static final int LONGEST = 15;

    /** The order in which code-length code lengths are stored (section 3.5). */
    private static final int[] ORDER = {1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    /** The fixed code for code-length code lengths (section 3.5), by the next 4 bits: its width and its value. */
    private static final int[] WIDTHS = {2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4};
    private static final int[] VALUES = {0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5};

    private final int[] table;
    private final int root;

    private Prefix(final int[] table, final int root) {
        this.table = table;
        this.root = root;
    }

    /**
     * A code with one symbol, which takes no bits.
     *
     * @param symbol the symbol
     * @return the code
     */
    static Prefix single(final int symbol) {
        return new Prefix(new int[] {symbol}, 0);
    }

    /**
     * The code for {@code lengths} (0 for an unused symbol), which must be complete.
     *
     * @param lengths the code length of each symbol
     * @param root the root table width
     * @return the code
     */
    static Prefix of(final int[] lengths, final int root) {
        final var counts = new int[LONGEST + 1];
        var longest = 0;
        for (final var length : lengths) {
            if (length != 0) {
                counts[length]++;
                longest = Math.max(longest, length);
            }
        }
        final var next = new int[LONGEST + 1];
        var code = 0;
        for (var bits = 1; bits <= LONGEST; bits++) {
            next[bits] = code;
            code = (code + counts[bits]) << 1;
        }
        final var width = Math.min(longest, root);
        final var size = 1 << width;
        final var mask = size - 1;
        // Bit-reversed codes, so a table index is the next bits as read.
        final var codes = new int[lengths.length];
        for (var symbol = 0; symbol < lengths.length; symbol++) {
            final var length = lengths[symbol];
            if (length != 0) {
                codes[symbol] = Integer.reverse(next[length]++) >>> (32 - length);
            }
        }
        // One second-level table per root index, as deep as the longest code sharing it.
        final var depths = new int[size];
        for (var symbol = 0; symbol < lengths.length; symbol++) {
            final var length = lengths[symbol];
            if (length > width) {
                final var index = codes[symbol] & mask;
                depths[index] = Math.max(depths[index], length);
            }
        }
        final var offsets = new int[size];
        var total = size;
        for (var index = 0; index < size; index++) {
            if (depths[index] != 0) {
                offsets[index] = total;
                total += 1 << (depths[index] - width);
            }
        }
        final var table = new int[total];
        for (var index = 0; index < size; index++) {
            if (depths[index] != 0) {
                table[index] = (16 + depths[index] - width) << 16 | offsets[index];
            }
        }
        for (var symbol = 0; symbol < lengths.length; symbol++) {
            final var length = lengths[symbol];
            if (length == 0) {
                continue;
            }
            final var entry = length << 16 | symbol;
            final var reversed = codes[symbol];
            if (length <= width) {
                for (var i = reversed; i < size; i += 1 << length) {
                    table[i] = entry;
                }
            } else {
                final var index = reversed & mask;
                final var end = offsets[index] + (1 << (depths[index] - width));
                for (var i = offsets[index] + (reversed >> width); i < end; i += 1 << (length - width)) {
                    table[i] = entry;
                }
            }
        }
        return new Prefix(table, width);
    }

    /**
     * Reads one symbol.
     *
     * @param reader the input
     * @return the symbol
     */
    int read(final BitReader reader) {
        final var bits = reader.peek(LONGEST);
        var entry = table[bits & ((1 << root) - 1)];
        var length = entry >>> 16;
        if (length > LONGEST) {
            entry = table[(entry & 0xFFFF) + ((bits >>> root) & ((1 << (length - 16)) - 1))];
            length = entry >>> 16;
        }
        reader.skip(length);
        return entry & 0xFFFF;
    }

    /**
     * Reads a prefix code over {@code alphabet} symbols (section 3.4 or 3.5).
     *
     * @param reader the input
     * @param alphabet the alphabet size
     * @return the code
     */
    static Prefix read(final BitReader reader, final int alphabet) {
        final var skip = reader.bits(2);
        if (skip == 1) {
            return simple(reader, alphabet);
        }
        return of(lengths(reader, alphabet, skip), ROOT);
    }

    private static Prefix simple(final BitReader reader, final int alphabet) {
        final var count = reader.bits(2) + 1;
        final var width = 32 - Integer.numberOfLeadingZeros(alphabet - 1);
        final var symbols = new int[count];
        for (var i = 0; i < count; i++) {
            final var symbol = reader.bits(width);
            if (symbol >= alphabet) {
                throw Malformed.format("simple prefix code symbol " + symbol + " is outside the alphabet");
            }
            for (var j = 0; j < i; j++) {
                if (symbols[j] == symbol) {
                    throw Malformed.format("simple prefix code has a duplicate symbol");
                }
            }
            symbols[i] = symbol;
        }
        if (count == 1) {
            return single(symbols[0]);
        }
        final int[] shape = switch (count) {
            case 2 -> new int[] {1, 1};
            case 3 -> new int[] {1, 2, 2};
            default -> reader.bit() == 0 ? new int[] {2, 2, 2, 2} : new int[] {1, 2, 3, 3};
        };
        final var lengths = new int[alphabet];
        for (var i = 0; i < count; i++) {
            lengths[symbols[i]] = shape[i];
        }
        return of(lengths, ROOT);
    }

    /**
     * Reads the code lengths of a complex prefix code over {@code alphabet} symbols, after its 2-bit HSKIP value
     * (section 3.5). The lengths form a complete code.
     */
    static int[] lengths(final BitReader reader, final int alphabet, final int skip) {
        final var lengthLengths = new int[18];
        var space = 32;
        var used = 0;
        for (var i = skip; i < ORDER.length; i++) {
            final var bits = reader.peek(4);
            reader.skip(WIDTHS[bits]);
            final var length = VALUES[bits];
            lengthLengths[ORDER[i]] = length;
            if (length != 0) {
                space -= 32 >> length;
                used++;
                if (space <= 0) {
                    break;
                }
            }
        }
        if (used != 1 && space != 0) {
            throw Malformed.format("code-length code is not complete");
        }
        final Prefix code;
        if (used == 1) {
            var symbol = 0;
            while (lengthLengths[symbol] == 0) {
                symbol++;
            }
            code = single(symbol);
        } else {
            code = of(lengthLengths, 5);
        }
        final var lengths = new int[alphabet];
        final var full = 1 << LONGEST;
        var free = full;
        var symbol = 0;
        var previous = 8;
        var repeat = 0;
        var repeated = 0;
        while (symbol < alphabet && free > 0) {
            final var length = code.read(reader);
            if (length < 16) {
                repeat = 0;
                lengths[symbol++] = length;
                if (length != 0) {
                    previous = length;
                    free -= full >> length;
                }
                continue;
            }
            final var extra = length == 16 ? 2 : 3;
            final var value = length == 16 ? previous : 0;
            if (repeated != value) {
                repeat = 0;
                repeated = value;
            }
            final var old = repeat;
            if (repeat > 0) {
                repeat = (repeat - 2) << extra;
            }
            repeat += reader.bits(extra) + 3;
            final var count = repeat - old;
            if (count > alphabet - symbol) {
                throw Malformed.format("code length repeat runs past the alphabet");
            }
            if (value != 0) {
                Arrays.fill(lengths, symbol, symbol + count, value);
                free -= count * (full >> value);
            }
            symbol += count;
        }
        if (free != 0) {
            throw Malformed.format(free > 0 ? "prefix code is incomplete" : "prefix code is over-subscribed");
        }
        return lengths;
    }
}
