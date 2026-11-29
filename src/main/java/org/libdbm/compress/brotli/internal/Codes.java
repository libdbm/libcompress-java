package org.libdbm.compress.brotli.internal;

import org.libdbm.compress.internal.Lengths;

/**
 * A prefix code chosen for a histogram, and its description (RFC 7932 sections 3.4 and 3.5).
 */
final class Codes {

    /** The order in which code-length code lengths are stored (section 3.5). */
    private static final int[] ORDER = {1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15};

    /** The fixed code for code-length code lengths 0-5 (section 3.5): the bits as written, and their count. */
    private static final int[] PATTERNS = {0, 7, 3, 2, 1, 15};
    private static final int[] WIDTHS = {2, 4, 3, 2, 2, 4};

    private final int[] lengths;
    private final int[] codes;

    /** The one symbol of a zero-bit code, or -1. */
    private final int single;

    private Codes(final int[] lengths, final int[] codes, final int single) {
        this.lengths = lengths;
        this.codes = codes;
        this.single = single;
    }

    /**
     * The code for {@code counts}, with lengths of at most 15 bits. A single used symbol takes zero bits; with none
     * used, symbol 0 has that zero-bit code.
     *
     * @param counts the symbol frequencies
     * @param builder the length builder, whose working arrays are reused between codes
     * @return the code
     */
    static Codes build(final int[] counts, final Lengths builder) {
        var used = 0;
        var first = 0;
        for (var symbol = 0; symbol < counts.length; symbol++) {
            if (counts[symbol] > 0) {
                if (used == 0) {
                    first = symbol;
                }
                used++;
            }
        }
        if (used <= 1) {
            return new Codes(new int[counts.length], new int[counts.length], first);
        }
        final var lengths = builder.limited(counts, counts.length, 15, new int[counts.length]);
        return new Codes(lengths, canonical(lengths), -1);
    }

    /**
     * Writes {@code symbol}'s code.
     *
     * @param writer the output
     * @param symbol the symbol
     */
    void put(final BitWriter writer, final int symbol) {
        final var length = lengths[symbol];
        if (length != 0) {
            writer.bits(codes[symbol], length);
        }
    }

    /**
     * Writes the code's description for an alphabet of as many symbols as the histogram had.
     *
     * @param writer the output
     */
    void describe(final BitWriter writer) {
        final var alphabet = lengths.length;
        final var width = 32 - Integer.numberOfLeadingZeros(alphabet - 1);
        if (single >= 0) {
            writer.bits(1, 2);
            writer.bits(0, 2);
            writer.bits(single, width);
            return;
        }
        // Up to four used symbols have a simple description; a fifth needs the complex one.
        final var used = new int[4];
        var count = 0;
        for (var symbol = 0; symbol < alphabet; symbol++) {
            if (lengths[symbol] != 0) {
                if (count == used.length) {
                    complex(writer);
                    return;
                }
                used[count++] = symbol;
            }
        }
        simple(writer, used, count, width);
    }

    private void simple(final BitWriter writer, final int[] used, final int count, final int width) {
        // A stable sort by increasing length: the decoder assigns the lengths 1,1 / 1,2,2 / 2,2,2,2 or 1,2,3,3 to
        // the symbols in the order they are written.
        for (var i = 1; i < count; i++) {
            final var symbol = used[i];
            var j = i;
            while (j > 0 && lengths[used[j - 1]] > lengths[symbol]) {
                used[j] = used[j - 1];
                j--;
            }
            used[j] = symbol;
        }
        writer.bits(1, 2);
        writer.bits(count - 1, 2);
        for (var i = 0; i < count; i++) {
            writer.bits(used[i], width);
        }
        if (count == 4) {
            writer.bits(lengths[used[0]] == 1 ? 1 : 0, 1);
        }
    }

    private void complex(final BitWriter writer) {
        var last = lengths.length;
        while (lengths[last - 1] == 0) {
            last--;
        }
        final var runs = new Runs(last);
        runs.encode(lengths, last);

        final var counts = new int[18];
        for (var i = 0; i < runs.size; i++) {
            counts[runs.symbols[i]]++;
        }
        var distinct = 0;
        for (final var count : counts) {
            if (count > 0) {
                distinct++;
            }
        }
        final int[] lengthLengths;
        if (distinct == 1) {
            lengthLengths = new int[18];
            lengthLengths[runs.symbols[0]] = 1;
        } else {
            lengthLengths = Lengths.limited(counts, 5);
        }
        final var lengthCodes = canonical(lengthLengths);

        var skip = 0;
        if (lengthLengths[ORDER[0]] == 0 && lengthLengths[ORDER[1]] == 0) {
            skip = lengthLengths[ORDER[2]] == 0 ? 3 : 2;
        }
        // The decoder reads entries until the code space is used up, so stop at the last used entry; with one used
        // entry it reads all of them.
        var end = ORDER.length;
        if (distinct > 1) {
            while (lengthLengths[ORDER[end - 1]] == 0) {
                end--;
            }
        }
        writer.bits(skip, 2);
        for (var i = skip; i < end; i++) {
            final var length = lengthLengths[ORDER[i]];
            writer.bits(PATTERNS[length], WIDTHS[length]);
        }
        for (var i = 0; i < runs.size; i++) {
            final var symbol = runs.symbols[i];
            if (distinct > 1) {
                writer.bits(lengthCodes[symbol], lengthLengths[symbol]);
            }
            if (symbol == 16) {
                writer.bits(runs.extras[i], 2);
            } else if (symbol == 17) {
                writer.bits(runs.extras[i], 3);
            }
        }
    }

    /**
     * Code lengths run-length coded with repeat codes 16 and 17 (section 3.5), as the reference encoder's
     * {@code BrotliWriteHuffmanTree}.
     */
    private static final class Runs {

        private final int[] symbols;
        private final int[] extras;
        private int size;

        private Runs(final int count) {
            // No run takes more entries than the lengths it codes.
            this.symbols = new int[count];
            this.extras = new int[count];
        }

        private void encode(final int[] lengths, final int count) {
            var previous = 8;
            var i = 0;
            while (i < count) {
                final var value = lengths[i];
                var run = 1;
                while (i + run < count && lengths[i + run] == value) {
                    run++;
                }
                if (value == 0) {
                    zeros(run);
                } else {
                    repeats(previous, value, run);
                    previous = value;
                }
                i += run;
            }
        }

        private void add(final int symbol, final int extra) {
            symbols[size] = symbol;
            extras[size] = extra;
            size++;
        }

        private void zeros(final int count) {
            var run = count;
            if (run == 11) {
                add(0, 0);
                run--;
            }
            if (run < 3) {
                for (var i = 0; i < run; i++) {
                    add(0, 0);
                }
                return;
            }
            final var start = size;
            run -= 3;
            while (true) {
                add(17, run & 7);
                run >>= 3;
                if (run == 0) {
                    break;
                }
                run--;
            }
            reverse(start);
        }

        private void repeats(final int previous, final int value, final int count) {
            var run = count;
            if (previous != value) {
                add(value, 0);
                run--;
            }
            if (run == 7) {
                add(value, 0);
                run--;
            }
            if (run < 3) {
                for (var i = 0; i < run; i++) {
                    add(value, 0);
                }
                return;
            }
            final var start = size;
            run -= 3;
            while (true) {
                add(16, run & 3);
                run >>= 2;
                if (run == 0) {
                    break;
                }
                run--;
            }
            reverse(start);
        }

        private void reverse(final int start) {
            var low = start;
            var high = size - 1;
            while (low < high) {
                final var symbol = symbols[low];
                symbols[low] = symbols[high];
                symbols[high] = symbol;
                final var extra = extras[low];
                extras[low] = extras[high];
                extras[high] = extra;
                low++;
                high--;
            }
        }
    }

    /**
     * Bit-reversed canonical codes for {@code lengths} (section 3.2), ready to write least significant bit first.
     *
     * @param lengths the code lengths
     * @return the codes
     */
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
        for (var symbol = 0; symbol < lengths.length; symbol++) {
            final var length = lengths[symbol];
            if (length != 0) {
                codes[symbol] = Integer.reverse(next[length]++) >>> (32 - length);
            }
        }
        return codes;
    }
}
