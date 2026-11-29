package org.libdbm.compress.lz4.internal;

import static org.libdbm.compress.internal.Views.INT;
import static org.libdbm.compress.internal.Views.LONG;
import static org.libdbm.compress.internal.Views.SHORT;

/**
 * The level 1 encoder for the linked blocks of a stream: the reference LZ4 fast loop of {@link Encoder}, with matches
 * that may reach back into the preceding 64KB of input. The hash table is kept from block to block and holds stream
 * positions, which stay valid when the writer slides its window down ({@link #slide}), so nothing is cleared or
 * seeded per block.
 */
final class Linked {

    private static final long PRIME = 889523592379L;
    private static final int MIN_MATCH = 4;
    private static final int MAX_OFFSET = 0xFFFF;
    private static final int HASH_LOG = 16;
    private static final int MF_LIMIT = 12;
    private static final int LAST_LITERALS = 5;
    private static final int SKIP_TRIGGER = 6;

    private final int[] table = new int[1 << HASH_LOG];

    /** The stream position of {@code data[0]}; positions in the table are this plus the index into data. */
    private int base;

    /**
     * Records that the writer moved its data down by {@code bytes}, so that the table's positions still name the
     * same input.
     *
     * @param bytes how far the data moved
     */
    void slide(final int bytes) {
        base += bytes;
    }

    /**
     * Encodes {@code data[start, end)} as one block whose matches may reach into {@code data[start - 64K, start)}.
     *
     * @param data the window followed by the block
     * @param start the first byte of the block
     * @param end the end of the block
     * @param output the destination
     * @param position the first byte written
     * @return the number of bytes written
     */
    int encode(final byte[] data, final int start, final int end, final byte[] output, final int position) {
        final var length = end - start;
        if (length <= MF_LIMIT) {
            return Encoder.last(data, start, end, output, position) - position;
        }
        final var limit = end - MF_LIMIT;
        final var stop = end - LAST_LITERALS;
        final var room = position + Encoder.bound(length);
        var op = position;
        var anchor = start;
        var index = start;
        var word = (long) LONG.get(data, index);
        var next = hash(word);

        while (true) {
            var forward = index;
            var attempts = 1 << SKIP_TRIGGER;
            var step = 1;
            int reference;
            int value;
            do {
                final var hash = next;
                value = (int) word;
                index = forward;
                forward += step;
                step = attempts++ >>> SKIP_TRIGGER;
                if (forward > limit) {
                    return Encoder.last(data, anchor, end, output, op) - position;
                }
                reference = table[hash] - base;
                word = (long) LONG.get(data, forward);
                next = hash(word);
                table[hash] = index + base;
            } while (far(index, reference) || (int) INT.get(data, reference) != value);

            while (index > anchor && reference > 0 && data[index - 1] == data[reference - 1]) {
                index--;
                reference--;
            }
            var token = op++;
            final var literals = index - anchor;
            op = Encoder.literal(output, op, token, literals);
            Encoder.copy(data, anchor, output, op, literals, room);
            op += literals;

            while (true) {
                final var size = Encoder.count(data, index + MIN_MATCH, reference + MIN_MATCH, stop);
                SHORT.set(output, op, (short) (index - reference));
                op += 2;
                op = Encoder.match(output, op, token, size + MIN_MATCH);
                index += size + MIN_MATCH;
                anchor = index;
                if (index > limit) {
                    return Encoder.last(data, anchor, end, output, op) - position;
                }
                table[hash((long) LONG.get(data, index - 2))] = index - 2 + base;
                final var hash = hash((long) LONG.get(data, index));
                reference = table[hash] - base;
                table[hash] = index + base;
                if (far(index, reference) || (int) INT.get(data, reference) != (int) INT.get(data, index)) {
                    index++;
                    word = (long) LONG.get(data, index);
                    next = hash(word);
                    break;
                }
                token = op++;
                output[token] = 0;
            }
        }
    }

    /**
     * Whether {@code reference} is not 1 to 64K - 1 bytes before {@code index}: a stale, empty or wrapped table
     * entry. One that is in range is at index 0 or later, since a window of less than 64KB has never slid.
     */
    private static boolean far(final int index, final int reference) {
        return Integer.compareUnsigned(index - reference - 1, MAX_OFFSET) >= 0;
    }

    private static int hash(final long word) {
        return (int) (((word << 24) * PRIME) >>> (64 - HASH_LOG));
    }
}
