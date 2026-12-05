package com.libdbm.compress.deflate.internal;

import static com.libdbm.compress.internal.Views.LONG;
import static com.libdbm.compress.internal.Views.SHORT;

import com.libdbm.compress.internal.Malformed;

/**
 * The bit state and fast symbol loop shared by the one-shot {@link Inflater} and the streaming {@link Flow}: input
 * bits are taken least significant first from {@code input[next, end)}, with {@code count} of them buffered in
 * {@code hold}.
 */
abstract class Bitstream {

    byte[] input;
    int next;
    int end;
    long hold;
    int count;

    /**
     * Decodes symbols while at least 16 input bytes remain and {@code op <= room}, so that neither end needs checking:
     * the bit buffer refills without a branch, and a root-table lookup takes 1 or 2 literals, up to 5 lookups per
     * refill. A distance may reach {@code back} bytes before {@code output[0]}.
     *
     * @return {@code ~op} at the end of the block, else {@code op} once either end is near
     */
    final int fast(final Huffman literals, final Huffman distances, final byte[] output, final int back,
            final int position, final int room) {
        final var table = literals.table;
        final var root = literals.root;
        // The root-table index masks (mask, close), and the masks that keep a subtable index inside its table (wrap,
        // span).
        final var wrap = table.length - 1;
        final var mask = ((1 << root) - 1) & wrap;
        final var near = distances.table;
        final var reach = distances.root;
        final var span = near.length - 1;
        final var close = ((1 << reach) - 1) & span;
        final var safe = end - 16;
        final var source = input;
        final var special = Huffman.SUBTABLE | Huffman.EXCEPTION;
        var bits = hold;
        var have = count;
        var at = next;
        var op = position;
        do {
            // After refill have >= 56; each root literal takes at most 11 bits, so 5 lookups leave have >= 1 and each
            // lookup sees at least 12 valid bits. Bits 4-5 of every entry are 0, so bits >>>= entry needs no mask.
            bits |= (long) LONG.get(source, at) << have;
            at += (63 - have) >>> 3;
            have |= 56;
            var entry = table[(int) bits & mask];
            if (entry < 0) {
                bits >>>= entry;
                SHORT.set(output, op, (short) (entry >>> 15));
                op += (entry >>> 6) & 3;
                have -= entry & 0xF;
                entry = table[(int) bits & mask];
                if (entry < 0) {
                    bits >>>= entry;
                    SHORT.set(output, op, (short) (entry >>> 15));
                    op += (entry >>> 6) & 3;
                    have -= entry & 0xF;
                    entry = table[(int) bits & mask];
                    if (entry < 0) {
                        bits >>>= entry;
                        SHORT.set(output, op, (short) (entry >>> 15));
                        op += (entry >>> 6) & 3;
                        have -= entry & 0xF;
                        entry = table[(int) bits & mask];
                        if (entry < 0) {
                            bits >>>= entry;
                            SHORT.set(output, op, (short) (entry >>> 15));
                            op += (entry >>> 6) & 3;
                            have -= entry & 0xF;
                            entry = table[(int) bits & mask];
                            if (entry < 0) {
                                bits >>>= entry;
                                SHORT.set(output, op, (short) (entry >>> 15));
                                op += (entry >>> 6) & 3;
                                have -= entry & 0xF;
                                continue;
                            }
                        }
                    }
                }
                // Branchless refill before a match or subtable lookup: at least 1 literal was consumed, so have <= 62.
                bits |= (long) LONG.get(source, at) << have;
                at += (63 - have) >>> 3;
                have |= 56;
            }
            if ((entry & special) != 0) {
                if ((entry & Huffman.SUBTABLE) != 0) {
                    entry = table[((entry >>> 16) + (int) ((bits >>> root) & ((1L << ((entry >>> 11) & 0xF)) - 1)))
                            & wrap];
                    if (entry < 0) {
                        bits >>>= entry;
                        have -= entry & 0xF;
                        output[op++] = (byte) (entry >>> 15);
                        continue;
                    }
                }
                if ((entry & Huffman.EXCEPTION) != 0) {
                    if ((entry & Huffman.END) != 0) {
                        hold = bits >>> entry;
                        count = have - (entry & 0xF);
                        next = at;
                        return ~op;
                    }
                    throw Inflater.invalid(entry);
                }
            }
            bits >>>= entry;
            var more = (entry >>> 11) & 0xF;
            final var length = (entry >>> 16) + ((int) bits & ((1 << more) - 1));
            bits >>>= more;
            have -= (entry & 0xF) + more;
            var link = near[(int) bits & close];
            if ((link & special) != 0) {
                if ((link & Huffman.SUBTABLE) != 0) {
                    link = near[((link >>> 16) + (int) ((bits >>> reach) & ((1L << ((link >>> 11) & 0xF)) - 1)))
                            & span];
                }
                if ((link & Huffman.EXCEPTION) != 0) {
                    throw Inflater.far(link);
                }
            }
            bits >>>= link;
            more = (link >>> 11) & 0xF;
            final var distance = (link >>> 16) + ((int) bits & ((1 << more) - 1));
            bits >>>= more;
            have -= (link & 0xF) + more;
            if (distance > back + op) {
                throw Malformed.format("Distance exceeds output size: distance=" + distance
                        + ", outputLength=" + (back + op));
            }
            op = copy(output, op, distance, length);
        } while (at <= safe && op <= room);
        hold = bits;
        count = have;
        next = at;
        return op;
    }

    /**
     * Match copy for {@link #fast}, where at least 258 + 32 bytes remain past
     * {@code op} so wide copies need no bounds check and {@code distance >= 16} avoids store-to-load stalls.
     */
    private static int copy(final byte[] output, final int op, final int distance, final int length) {
        final var from = op - distance;
        final var stop = op + length;
        if (distance >= 16) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                LONG.set(output, op + i + 8, (long) LONG.get(output, from + i + 8));
                i += 16;
            } while (i < length);
        } else if (distance >= 8) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                i += 8;
            } while (i < length);
        } else if (distance == 1) {
            final var word = (output[from] & 0xFFL) * 0x0101010101010101L;
            var i = 0;
            do {
                LONG.set(output, op + i, word);
                i += 8;
            } while (i < length);
        } else {
            var to = op;
            while (to - from < 8) {
                LONG.set(output, to, (long) LONG.get(output, from));
                to += to - from;
            }
            for (var at = from; to < stop; to += 8, at += 8) {
                LONG.set(output, to, (long) LONG.get(output, at));
            }
        }
        return stop;
    }
}
