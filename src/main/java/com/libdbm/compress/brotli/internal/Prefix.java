package com.libdbm.compress.brotli.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * A canonical prefix code (RFC 7932 section 3.2) with a two-level lookup table, and the readers of the simple and
 * complex code descriptions (sections 3.4 and 3.5).
 *
 * <p>A direct entry ({@code >= 0}) packs {@code symbol << 16 | length} with {@code length} in bits 0-3 and bits 4-5
 * always zero, so {@code bits >>>= entry} shifts without masking and {@code entry >>> 16} yields the symbol. A link to
 * a second-level subtable ({@code < 0}) has the sign bit set: {@code Integer.MIN_VALUE | offset << 16 | subMask}, where
 * {@code subMask = (1 << subBits) - 1} fits in bits 0-6.
 */
final class Prefix {

    /** Root table width for multi-tree literals (9 bits = 512 entries, 2KB per tree). */
    static final int LITERAL_ROOT = 9;

    /** Root table width for a single literal tree (10 bits = 1024 entries, 4KB). */
    static final int SINGLE_LITERAL_ROOT = 10;

    /** Root table width for insert-and-copy command trees (10 bits = 1024 entries, 4KB). */
    static final int COMMAND_ROOT = 10;

    /** Root table width for distance trees (9 bits = 512 entries, 2KB). */
    static final int DISTANCE_ROOT = 9;

    /** Default root table width for small alphabets (block type/count and context maps). */
    private static final int ROOT = 8;

    /** The longest code a Brotli prefix code may have (section 3.5). */
    private static final int LONGEST = 15;

    /** The order in which code-length code lengths are stored (section 3.5). */
    private static final int[] ORDER = {1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    /** The fixed code for code-length code lengths (section 3.5), by the next 4 bits: its width and its value. */
    private static final int[] WIDTHS = {2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4};
    private static final int[] VALUES = {0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5};

    private static final int[] SHAPE_2 = {1, 1};
    private static final int[] SHAPE_3 = {1, 2, 2};
    private static final int[] SHAPE_4A = {2, 2, 2, 2};
    private static final int[] SHAPE_4B = {1, 2, 3, 3};

    /** Reusable work arrays for building prefix tables without per-tree temporary allocations. */
    static final class Scratch {
        final int[] counts = new int[LONGEST + 1];
        final int[] next = new int[LONGEST + 1];
        final int[] lengthLengths = new int[18];
        final int[] simpleSymbols = new int[4];
        int[] codes = new int[704];
        int[] lengths = new int[704];
        int[] depths = new int[1 << COMMAND_ROOT];
        int[] offsets = new int[1 << COMMAND_ROOT];
    }

    final int[] table;
    final int root;
    final int mask;

    private Prefix(final int[] table, final int root) {
        this.table = table;
        this.root = root;
        this.mask = (1 << root) - 1;
    }

    /**
     * A code with one symbol, which takes no bits.
     *
     * @param symbol the symbol
     * @return the code
     */
    static Prefix single(final int symbol) {
        return new Prefix(new int[] {symbol << 16}, 0);
    }

    private static Prefix of(final int[] lengths, final int alphabet, final int root, final Scratch scratch) {
        final var counts = scratch.counts;
        Arrays.fill(counts, 0);
        var longest = 0;
        for (var i = 0; i < alphabet; i++) {
            final var length = lengths[i];
            if (length != 0) {
                counts[length]++;
                if (length > longest) {
                    longest = length;
                }
            }
        }
        final var next = scratch.next;
        var code = 0;
        for (var bits = 1; bits <= longest; bits++) {
            next[bits] = code;
            code = (code + counts[bits]) << 1;
        }
        final var width = Math.min(longest, root);
        final var size = 1 << width;
        final var mask = size - 1;
        if (scratch.codes.length < alphabet) {
            scratch.codes = new int[alphabet];
        }
        final var codes = scratch.codes;
        for (var symbol = 0; symbol < alphabet; symbol++) {
            final var length = lengths[symbol];
            if (length != 0) {
                codes[symbol] = Integer.reverse(next[length]++) >>> (32 - length);
            }
        }
        if (longest <= width) {
            final var table = new int[size];
            for (var symbol = 0; symbol < alphabet; symbol++) {
                final var length = lengths[symbol];
                if (length == 0) {
                    continue;
                }
                final var entry = symbol << 16 | length;
                final var step = 1 << length;
                for (var i = codes[symbol]; i < size; i += step) {
                    table[i] = entry;
                }
            }
            return new Prefix(table, width);
        }
        if (scratch.depths.length < size) {
            scratch.depths = new int[size];
            scratch.offsets = new int[size];
        }
        final var depths = scratch.depths;
        final var offsets = scratch.offsets;
        Arrays.fill(depths, 0, size, 0);
        for (var symbol = 0; symbol < alphabet; symbol++) {
            final var length = lengths[symbol];
            if (length > width) {
                final var index = codes[symbol] & mask;
                if (length > depths[index]) {
                    depths[index] = length;
                }
            }
        }
        var total = size;
        for (var index = 0; index < size; index++) {
            if (depths[index] != 0) {
                offsets[index] = total;
                total += 1 << (depths[index] - width);
            }
        }
        final var table = new int[total];
        for (var index = 0; index < size; index++) {
            final var depth = depths[index];
            if (depth != 0) {
                final var subMask = (1 << (depth - width)) - 1;
                table[index] = Integer.MIN_VALUE | offsets[index] << 16 | subMask;
            }
        }
        for (var symbol = 0; symbol < alphabet; symbol++) {
            final var length = lengths[symbol];
            if (length == 0) {
                continue;
            }
            final var entry = symbol << 16 | length;
            final var reversed = codes[symbol];
            if (length <= width) {
                final var step = 1 << length;
                for (var i = reversed; i < size; i += step) {
                    table[i] = entry;
                }
            } else {
                final var index = reversed & mask;
                final var base = offsets[index];
                final var end = base + (1 << (depths[index] - width));
                final var step = 1 << (length - width);
                for (var i = base + (reversed >> width); i < end; i += step) {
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
        var entry = table[bits & mask];
        if (entry < 0) {
            entry = table[((entry >>> 16) & 0x7FFF) + ((bits >>> root) & (entry & 0x7F))];
        }
        reader.skip(entry & 0xF);
        return entry >>> 16;
    }

    /**
     * Reads a prefix code over {@code alphabet} symbols (section 3.4 or 3.5).
     *
     * @param reader the input
     * @param alphabet the alphabet size
     * @return the code
     */
    static Prefix read(final BitReader reader, final int alphabet) {
        return read(reader, alphabet, ROOT, new Scratch());
    }

    /**
     * Reads a prefix code over {@code alphabet} symbols with root width {@code root}, reusing {@code scratch}.
     */
    static Prefix read(final BitReader reader, final int alphabet, final int root, final Scratch scratch) {
        final var skip = reader.bits(2);
        if (skip == 1) {
            return simple(reader, alphabet, root, scratch);
        }
        readLengths(reader, alphabet, skip, scratch);
        return of(scratch.lengths, alphabet, root, scratch);
    }

    private static Prefix simple(final BitReader reader, final int alphabet, final int root, final Scratch scratch) {
        final var count = reader.bits(2) + 1;
        final var width = 32 - Integer.numberOfLeadingZeros(alphabet - 1);
        final var symbols = scratch.simpleSymbols;
        for (var i = 0; i < count; i++) {
            final var symbol = reader.bits(width);
            if (symbol >= alphabet) {
                throw Malformed.format("Simple prefix code symbol " + symbol + " is outside the alphabet");
            }
            for (var j = 0; j < i; j++) {
                if (symbols[j] == symbol) {
                    throw Malformed.format("Simple prefix code has a duplicate symbol");
                }
            }
            symbols[i] = symbol;
        }
        if (count == 1) {
            return single(symbols[0]);
        }
        final int[] shape = switch (count) {
            case 2 -> SHAPE_2;
            case 3 -> SHAPE_3;
            default -> reader.bit() == 0 ? SHAPE_4A : SHAPE_4B;
        };
        if (scratch.lengths.length < alphabet) {
            scratch.lengths = new int[alphabet];
        }
        final var lengths = scratch.lengths;
        Arrays.fill(lengths, 0, alphabet, 0);
        for (var i = 0; i < count; i++) {
            lengths[symbols[i]] = shape[i];
        }
        return of(lengths, alphabet, root, scratch);
    }

    /**
     * Reads the code lengths of a complex prefix code over {@code alphabet} symbols, after its 2-bit HSKIP value
     * (section 3.5). The lengths form a complete code.
     */
    static int[] lengths(final BitReader reader, final int alphabet, final int skip) {
        final var scratch = new Scratch();
        readLengths(reader, alphabet, skip, scratch);
        return Arrays.copyOf(scratch.lengths, alphabet);
    }

    private static void readLengths(final BitReader reader, final int alphabet, final int skip,
            final Scratch scratch) {
        final var lengthLengths = scratch.lengthLengths;
        Arrays.fill(lengthLengths, 0);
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
            throw Malformed.format("Code-length code is not complete");
        }
        final Prefix code;
        if (used == 1) {
            var symbol = 0;
            while (lengthLengths[symbol] == 0) {
                symbol++;
            }
            code = single(symbol);
        } else {
            code = of(lengthLengths, 18, 5, scratch);
        }
        if (scratch.lengths.length < alphabet) {
            scratch.lengths = new int[alphabet];
        }
        final var lengths = scratch.lengths;
        Arrays.fill(lengths, 0, alphabet, 0);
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
                throw Malformed.format("Code length repeat runs past the alphabet");
            }
            if (value != 0) {
                Arrays.fill(lengths, symbol, symbol + count, value);
                free -= count * (full >> value);
            }
            symbol += count;
        }
        if (free != 0) {
            throw Malformed.format(free > 0 ? "Prefix code is incomplete" : "Prefix code is over-subscribed");
        }
    }
}
