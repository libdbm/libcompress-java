package org.libdbm.compress.snappy.internal;

import static org.libdbm.compress.internal.Views.INT;
import static org.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;
import org.libdbm.compress.internal.ArrayCompressor;
import org.libdbm.compress.internal.Blocks;
import org.libdbm.compress.internal.Varint;

/**
 * The Snappy raw block encoder. It uses the reference encoder's match search, which probes further apart after
 * repeated misses, and its rule for splitting long copies.
 */
public final class Encoder extends ArrayCompressor {

    private static final int MULTIPLIER = 0x1E35A7BD;
    private static final int MIN_BLOCK = 16;
    private static final int BLOCK = 65536;
    private static final int MAX_TABLE = 16384;
    private static final int MARGIN = 15;

    private final int[] table = new int[MAX_TABLE];

    /**
     * The largest raw block for {@code length} input bytes: {@code 10 + length + length / 60 + 16}.
     *
     * @param length the input length
     * @return the bound
     */
    public static int bound(final int length) {
        final var bound = 10L + length + length / 60L + 16L;
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("input too large for one Snappy array: " + length);
        }
        return (int) bound;
    }

    @Override
    protected int room(final int length) {
        return bound(length);
    }

    @Override
    protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position) {
        if (length == 0) {
            output[position] = 0;
            return 1;
        }
        var op = position + Varint.write(length, output, position);
        final var largest = Math.min(length, BLOCK);
        final var size = Math.min(MAX_TABLE, 1 << Math.max(8, 32 - Integer.numberOfLeadingZeros(largest - 1)));
        final var end = offset + length;
        var at = offset;
        while (at < end) {
            final var stop = at + Math.min(BLOCK, end - at);
            op = block(input, at, stop - at, output, op, size);
            at = stop;
        }
        return op - position;
    }

    private int block(final byte[] input, final int offset, final int length, final byte[] output,
            final int position, final int size) {
        final var end = offset + length;
        var op = position;
        var literal = offset;
        if (length < MIN_BLOCK) {
            return emit(input, literal, length, output, op);
        }
        // As the reference, every entry starts at the block start, so a candidate is always a position in the block.
        Arrays.fill(table, 0, size, offset);
        final var shift = 32 - Integer.numberOfTrailingZeros(size);
        final var limit = end - MARGIN;
        var ip = offset + 1;
        search:
        while (true) {
            // Look further apart the longer no match is found: one byte at a time for the first 32 misses, then two.
            var skip = 32;
            var next = ip;
            int candidate;
            int word;
            do {
                ip = next;
                final var step = skip >> 5;
                skip += step;
                next = ip + step;
                if (next > limit) {
                    break search;
                }
                word = (int) INT.get(input, ip);
                final var hash = (word * MULTIPLIER) >>> shift;
                candidate = table[hash];
                table[hash] = ip;
            } while (word != (int) INT.get(input, candidate));

            op = emit(input, literal, ip - literal, output, op);
            // Emit copies for as long as another match starts where one ends.
            do {
                final var stop = extend(input, ip + 4, candidate + 4, end);
                op = copy(output, op, ip - candidate, stop - ip);
                ip = stop;
                literal = ip;
                if (ip >= limit) {
                    break search;
                }
                table[((int) INT.get(input, ip - 1) * MULTIPLIER) >>> shift] = ip - 1;
                word = (int) INT.get(input, ip);
                final var hash = (word * MULTIPLIER) >>> shift;
                candidate = table[hash];
                table[hash] = ip;
            } while (word == (int) INT.get(input, candidate));
            ip++;
        }
        if (literal < end) {
            op = emit(input, literal, end - literal, output, op);
        }
        return op;
    }

    private static int extend(final byte[] input, final int at, final int from, final int end) {
        if (at + 8 <= end) {
            final var difference = (long) LONG.get(input, at) ^ (long) LONG.get(input, from);
            if (difference != 0) {
                return at + (Long.numberOfTrailingZeros(difference) >>> 3);
            }
        }
        // Long matches: the JDK's vectorized mismatch.
        final var length = end - at;
        final var mismatch = Arrays.mismatch(input, at, end, input, from, from + length);
        return at + (mismatch < 0 ? length : mismatch);
    }

    private static int emit(final byte[] input, final int offset, final int length, final byte[] output,
            final int position) {
        var op = position;
        final var value = length - 1;
        if (length <= 60) {
            output[op++] = (byte) (value << 2);
        } else if (length <= 256) {
            output[op++] = (byte) (60 << 2);
            output[op++] = (byte) value;
        } else {
            // A literal lies within one block, so it is at most 65536 bytes: two length bytes.
            output[op++] = (byte) (61 << 2);
            output[op++] = (byte) value;
            output[op++] = (byte) (value >> 8);
        }
        // The 8-byte copy writes up to 7 bytes past the literal, which stay within the bound: the output grows past
        // the input by at most the varint and 1 byte per 65 input bytes (a 61-byte literal's 2-byte header, then a
        // 4-byte copy in 3 bytes), and the bound allows length / 60 and 21 bytes more.
        if (length <= 32 && input.length - offset - length >= 8) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(input, offset + i));
                i += 8;
            } while (i < length);
        } else {
            System.arraycopy(input, offset, output, op, length);
        }
        return op + length;
    }

    private static int copy(final byte[] output, final int position, final int offset, final int length) {
        var op = position;
        var left = length;
        while (left >= 68) {
            op = small(output, op, offset, 64);
            left -= 64;
        }
        if (left > 64) {
            op = small(output, op, offset, 60);
            left -= 60;
        }
        return small(output, op, offset, left);
    }

    private static int small(final byte[] output, final int position, final int offset, final int length) {
        if (length < 12 && offset < 2048) {
            output[position] = (byte) (1 | ((length - 4) << 2) | ((offset >> 8) << 5));
            output[position + 1] = (byte) offset;
            return position + 2;
        }
        output[position] = (byte) (2 | ((length - 1) << 2));
        output[position + 1] = (byte) offset;
        output[position + 2] = (byte) (offset >> 8);
        return position + 3;
    }
}
