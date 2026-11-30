package com.libdbm.compress.deflate.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * DEFLATE Huffman decode tables with libdeflate's two-level layout and entry format: a root table indexed by the next
 * input bits (least significant first), with subtables for longer codes. An entry holds the code length in bits 0-3, a
 * count of extra bits in bits 4-7 and a value in bits 16-30. The value of a literal is its byte, with {@link #LITERAL}
 * set; of a length or distance code, the base the extra bits are added to. A link to a subtable has {@link #SUBTABLE}
 * set, the subtable's offset as its value and its index width as its extra bits. The end of a block and an invalid
 * symbol have {@link #EXCEPTION} set, with their code length; the end of a block also has {@link #END}, and an invalid
 * symbol has the symbol as its value. A code no symbol has is {@link #EXCEPTION} alone, with a code length of 0.
 */
public final class Huffman {

    /** Code lengths, with entries that hold the symbol itself. */
    static final int PLAIN = 0;

    /** The literal/length alphabet. */
    static final int LITERALS_KIND = 1;

    /** The distance alphabet. */
    static final int DISTANCES_KIND = 2;

    /** Set in a literal's entry: the sign bit, so a literal tests as a negative entry. */
    static final int LITERAL = 1 << 31;

    /** Set in a link to a subtable. */
    static final int SUBTABLE = 1 << 8;

    /** Set for the end of a block and for an invalid code. */
    static final int EXCEPTION = 1 << 9;

    /** Set, with {@link #EXCEPTION}, for the end of a block. */
    static final int END = 1 << 10;

    private static final int[] LENGTH_BASE = {3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51,
        59, 67, 83, 99, 115, 131, 163, 195, 227, 258};
    private static final int[] LENGTH_EXTRA = {0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4,
        4, 5, 5, 5, 5, 0};
    private static final int[] DISTANCE_BASE = {1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385,
        513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577};
    private static final int[] DISTANCE_EXTRA = {0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9,
        10, 10, 11, 11, 12, 12, 13, 13};
    private static final int[] ROOTS = {7, 10, 8};

    /** The fixed literal/length table of RFC 1951 section 3.2.6. */
    public static final Huffman LITERALS;

    /** The fixed distance table: 30 five-bit codes, an incomplete code the RFC allows. */
    public static final Huffman DISTANCES;

    static {
        final var lengths = new int[288];
        for (var i = 0; i < 288; i++) {
            lengths[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
        }
        LITERALS = build(lengths, 0, 288, false, LITERALS_KIND);
        final var distances = new int[30];
        Arrays.fill(distances, 5);
        DISTANCES = build(distances, 0, 30, true, DISTANCES_KIND);
    }

    int[] table = new int[0];
    int root;
    /** The longest code in the table, in bits: what an unassigned code may take before it is known to be one. */
    int longest;
    private final int[] counts = new int[16];
    private final int[] starts = new int[16];
    private int[] reversed = new int[0];
    private int[] offsets = new int[0];

    /** An empty table, for {@link #rebuild} to fill and refill without allocating once it has grown. */
    Huffman() {
    }

    /**
     * The table for the canonical code with {@code lengths[offset, offset + count)}, in a new instance.
     *
     * @param lengths the code lengths, 0 to 15, by symbol
     * @param offset the first symbol's length
     * @param count the number of symbols
     * @param incomplete whether an incomplete code is allowed, as for the fixed distance table
     * @param kind {@link #PLAIN}, {@link #LITERALS_KIND} or {@link #DISTANCES_KIND}
     * @return the table
     * @throws Malformed for an over-subscribed code, or an incomplete one where not allowed
     */
    private static Huffman build(final int[] lengths, final int offset, final int count, final boolean incomplete,
            final int kind) {
        final var huffman = new Huffman();
        huffman.rebuild(lengths, offset, count, incomplete, kind);
        return huffman;
    }

    /**
     * Replaces this table with the one for the canonical code with {@code lengths[offset, offset + count)}, reusing
     * its arrays.
     *
     * @param lengths the code lengths, 0 to 15, by symbol
     * @param offset the first symbol's length
     * @param count the number of symbols
     * @param incomplete whether an incomplete code is allowed, as for the fixed distance table
     * @param kind {@link #PLAIN}, {@link #LITERALS_KIND} or {@link #DISTANCES_KIND}
     * @throws Malformed for an over-subscribed code, or an incomplete one where not allowed
     */
    void rebuild(final int[] lengths, final int offset, final int count, final boolean incomplete,
            final int kind) {
        Arrays.fill(counts, 0);
        var bits = 0;
        for (var i = 0; i < count; i++) {
            final var length = lengths[offset + i];
            counts[length]++;
            bits = Math.max(bits, length);
        }
        counts[0] = 0;
        if (bits > 0) {
            var left = 1;
            for (var width = 1; width <= 15; width++) {
                left = (left << 1) - counts[width];
                if (left < 0) {
                    throw Malformed.format("Over-subscribed Huffman code");
                }
            }
            // Incomplete codes are allowed only for the fixed tables, or a single 1-bit code (zlib's exception).
            if (left > 0 && !incomplete && bits > 1) {
                throw Malformed.format("Incomplete Huffman code");
            }
        }
        var code = 0;
        for (var length = 1; length <= 15; length++) {
            code = (code + counts[length - 1]) << 1;
            starts[length] = code;
        }
        if (reversed.length < count) {
            reversed = new int[count];
        }
        for (var symbol = 0; symbol < count; symbol++) {
            final var length = lengths[offset + symbol];
            reversed[symbol] = length == 0 ? 0 : Integer.reverse(starts[length]++) >>> (32 - length);
        }
        longest = bits;
        root = Math.min(bits, ROOTS[kind]);
        final var size = 1 << root;
        final var mask = size - 1;
        final var extra = bits - root;
        final var sub = 1 << extra;
        if (offsets.length < size) {
            offsets = new int[size];
        }
        Arrays.fill(offsets, 0, size, 0);
        var total = size;
        for (var symbol = 0; symbol < count; symbol++) {
            if (lengths[offset + symbol] > root && offsets[reversed[symbol] & mask] == 0) {
                offsets[reversed[symbol] & mask] = total;
                total += sub;
            }
        }
        if (table.length < total) {
            table = new int[total];
        }
        Arrays.fill(table, 0, total, EXCEPTION);
        for (var prefix = 0; prefix < size; prefix++) {
            if (offsets[prefix] != 0) {
                table[prefix] = offsets[prefix] << 16 | SUBTABLE | extra << 4;
            }
        }
        for (var symbol = 0; symbol < count; symbol++) {
            final var length = lengths[offset + symbol];
            if (length == 0) {
                continue;
            }
            final var entry = entry(kind, symbol) | length;
            final var value = reversed[symbol];
            if (length <= root) {
                for (var index = value; index < size; index += 1 << length) {
                    table[index] = entry;
                }
            } else {
                final var base = offsets[value & mask];
                for (var index = value >> root; index < sub; index += 1 << (length - root)) {
                    table[base + index] = entry;
                }
            }
        }
    }

    /** The entry for {@code symbol} of the alphabet {@code kind}, without its code length. */
    private static int entry(final int kind, final int symbol) {
        if (kind == PLAIN) {
            return symbol << 16;
        }
        if (kind == DISTANCES_KIND) {
            return symbol < 30 ? DISTANCE_BASE[symbol] << 16 | DISTANCE_EXTRA[symbol] << 4 : EXCEPTION | symbol << 16;
        }
        if (symbol < 256) {
            return LITERAL | symbol << 16;
        }
        if (symbol == 256) {
            return EXCEPTION | END;
        }
        return symbol <= 285 ? LENGTH_BASE[symbol - 257] << 16 | LENGTH_EXTRA[symbol - 257] << 4
                : EXCEPTION | symbol << 16;
    }
}
