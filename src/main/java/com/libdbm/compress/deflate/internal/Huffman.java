package com.libdbm.compress.deflate.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * DEFLATE Huffman decode tables with a two-level layout and double-literal root entries: a root table indexed by the
 * next input bits (least significant first), with subtables for longer codes.
 *
 * <p>A literal entry has {@link #LITERAL} (the sign bit, negative) set: bits 0-3 hold the total code bits consumed
 * ({@code len0 + len1} when two consecutive literals fit in the root, else {@code len0}; bits 4-5 are always zero so
 * {@code bits >>>= entry} shifts without masking), bits 6-7 hold the literal count (1 or 2), bits 8-10 are zero (clear
 * of the flag bits), bits 11-14 hold {@code len0} alone (used by the checked tail for exact partial-mode truncation),
 * bits 15-22 hold the first literal byte, and bits 23-30 hold the second literal byte.
 *
 * <p>Non-literal entries ({@code >= 0}) hold the code length in bits 0-3 (bits 4-5 always zero), extra bits (or
 * subtable index width) in bits 11-14, and the base value (or subtable offset) in bits 16-30. A link to a subtable
 * has {@link #SUBTABLE} set. End-of-block and invalid symbols have {@link #EXCEPTION} set, with {@link #END} also set
 * for end-of-block. An unassigned code is {@link #EXCEPTION} alone, with a code length of 0.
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
    private static final int[] ROOTS = {7, 11, 9};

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
        var shortest = 16;
        for (var i = 0; i < count; i++) {
            final var length = lengths[offset + i];
            counts[length]++;
            if (length > 0) {
                if (length > bits) {
                    bits = length;
                }
                if (i < 256 && length < shortest) {
                    shortest = length;
                }
            }
        }
        counts[0] = 0;
        var left = 1;
        if (bits > 0) {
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
        var total = size;
        if (extra > 0) {
            if (offsets.length < size) {
                offsets = new int[size];
            }
            Arrays.fill(offsets, 0, size, 0);
            for (var symbol = 0; symbol < count; symbol++) {
                if (lengths[offset + symbol] > root && offsets[reversed[symbol] & mask] == 0) {
                    offsets[reversed[symbol] & mask] = total;
                    total += sub;
                }
            }
        }
        if (table.length < total) {
            // A power of two, so a lookup masked with table.length - 1 is unchanged and needs no range check.
            table = new int[Math.max(1, Integer.highestOneBit(total - 1) << 1)];
        }
        if (bits == 0 || left > 0) {
            Arrays.fill(table, 0, total, EXCEPTION);
        }
        if (total > size) {
            for (var prefix = 0; prefix < size; prefix++) {
                if (offsets[prefix] != 0) {
                    table[prefix] = offsets[prefix] << 16 | SUBTABLE | extra << 11;
                }
            }
        }
        for (var symbol = 0; symbol < count; symbol++) {
            final var length = lengths[offset + symbol];
            if (length == 0) {
                continue;
            }
            final var base = entry(kind, symbol);
            final var entry = base < 0 ? base | length << 11 | length : base | length;
            final var value = reversed[symbol];
            if (length <= root) {
                for (var index = value; index < size; index += 1 << length) {
                    table[index] = entry;
                }
            } else {
                final var offsetBase = offsets[value & mask];
                for (var index = value >> root; index < sub; index += 1 << (length - root)) {
                    table[offsetBase + index] = entry;
                }
            }
        }
        if (kind == LITERALS_KIND && shortest * 2 <= root) {
            // Pair consecutive short literals whose combined bits fit in the root table: iterate only the literal
            // symbols short enough to pair (len0 <= root - shortest). Each slot value + (k << len0) has suffix k,
            // and table[k] always retains its own first literal's length (bits 11-14) and byte (bits 15-22) even if
            // already paired.
            final var maxFirst = root - shortest;
            final var literals = Math.min(count, 256);
            for (var symbol = 0; symbol < literals; symbol++) {
                final var len0 = lengths[offset + symbol];
                if (len0 > 0 && len0 <= maxFirst) {
                    final var first = LITERAL | symbol << 15 | len0 << 11;
                    final var limit = size >>> len0;
                    final var value = reversed[symbol];
                    for (var k = 0; k < limit; k++) {
                        final var second = table[k];
                        if (second < 0) {
                            final var len1 = (second >>> 11) & 0xF;
                            final var sum = len0 + len1;
                            if (sum <= root) {
                                table[value + (k << len0)] = first | (second & 0x7F8000) << 8 | 2 << 6 | sum;
                            }
                        }
                    }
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
            return symbol < 30 ? DISTANCE_BASE[symbol] << 16 | DISTANCE_EXTRA[symbol] << 11 : EXCEPTION | symbol << 16;
        }
        if (symbol < 256) {
            return LITERAL | symbol << 15 | 1 << 6;
        }
        if (symbol == 256) {
            return EXCEPTION | END;
        }
        return symbol <= 285 ? LENGTH_BASE[symbol - 257] << 16 | LENGTH_EXTRA[symbol - 257] << 11
                : EXCEPTION | symbol << 16;
    }
}
