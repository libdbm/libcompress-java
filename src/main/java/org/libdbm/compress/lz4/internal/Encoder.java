package org.libdbm.compress.lz4.internal;

import static org.libdbm.compress.internal.Views.INT;
import static org.libdbm.compress.internal.Views.LONG;
import static org.libdbm.compress.internal.Views.SHORT;

import java.lang.invoke.VarHandle;
import java.util.Arrays;
import org.libdbm.compress.internal.ArrayCompressor;
import org.libdbm.compress.internal.Blocks;

/**
 * The LZ4 block encoder over a {@code byte[]}: level 1 here, levels 2-9 in {@link High}, with {@link VarHandle} views
 * for 4- and 8-byte reads. Level 1 is the reference LZ4 fast loop: a 5-byte hash, a step that grows after every 64
 * misses, matches extended backwards, and a match tried at once at the position after each match.
 */
public final class Encoder extends ArrayCompressor {

    private static final long PRIME = 889523592379L;
    private static final int MIN_MATCH = 4;
    private static final int MAX_OFFSET = 0xFFFF;
    private static final int HASH_LOG = 12;
    private static final int MF_LIMIT = 12;
    private static final int LAST_LITERALS = 5;
    private static final int SKIP_TRIGGER = 6;

    private final int[] table;
    private final int level;
    private final High high;

    /**
     * An encoder at {@code level}: 1 for the fast encoder, 2-9 for high-compression mode.
     *
     * @param level the compression level
     */
    public Encoder(final int level) {
        this.level = level;
        this.high = level > 1 ? new High() : null;
        this.table = level > 1 ? null : new int[1 << HASH_LOG];
    }

    /**
     * The largest raw block for {@code length} input bytes: {@code length + length / 255 + 16}, the reference
     * {@code LZ4_COMPRESSBOUND}.
     *
     * @param length the input length
     * @return the bound
     */
    public static int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("length must not be negative: " + length);
        }
        final var size = (long) length + length / 255 + 16;
        if (size > Blocks.MAX) {
            throw new IllegalArgumentException("compressed size exceeds array limit for length: " + length);
        }
        return (int) size;
    }

    @Override
    protected int room(final int length) {
        return bound(length);
    }

    @Override
    protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position) {
        if (high != null) {
            return high.encode(input, offset, offset, offset + length, output, position, level);
        }
        final var end = offset + length;
        if (length <= MF_LIMIT) {
            return last(input, offset, end, output, position) - position;
        }
        final var log = Math.max(4, Math.min(HASH_LOG, 32 - Integer.numberOfLeadingZeros(length - 1)));
        final var mask = (1 << log) - 1;
        // Positions are relative to offset; an empty slot is 0, which the 4-byte comparison rejects or accepts
        // on the data alone.
        Arrays.fill(table, 0, 1 << log, 0);
        final var limit = end - MF_LIMIT;
        final var stop = end - LAST_LITERALS;
        final var room = position + bound(length);
        var op = position;
        var anchor = offset;
        var index = offset + 1;
        table[hash((long) LONG.get(input, offset), mask)] = 0;
        var word = (long) LONG.get(input, index);
        var next = hash(word, mask);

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
                    return last(input, anchor, end, output, op) - position;
                }
                reference = offset + table[hash];
                word = (long) LONG.get(input, forward);
                next = hash(word, mask);
                table[hash] = index - offset;
            } while ((int) INT.get(input, reference) != value || index - reference > MAX_OFFSET);

            while (index > anchor && reference > offset && input[index - 1] == input[reference - 1]) {
                index--;
                reference--;
            }
            var token = op++;
            final var literals = index - anchor;
            op = literal(output, op, token, literals);
            copy(input, anchor, output, op, literals, room);
            op += literals;

            while (true) {
                final var size = count(input, index + MIN_MATCH, reference + MIN_MATCH, stop);
                SHORT.set(output, op, (short) (index - reference));
                op += 2;
                op = match(output, op, token, size + MIN_MATCH);
                index += size + MIN_MATCH;
                anchor = index;
                if (index > limit) {
                    return last(input, anchor, end, output, op) - position;
                }
                table[hash((long) LONG.get(input, index - 2), mask)] = index - 2 - offset;
                final var hash = hash((long) LONG.get(input, index), mask);
                reference = offset + table[hash];
                table[hash] = index - offset;
                if (index - reference > MAX_OFFSET || (int) INT.get(input, reference) != (int) INT.get(input, index)) {
                    index++;
                    word = (long) LONG.get(input, index);
                    next = hash(word, mask);
                    break;
                }
                token = op++;
                output[token] = 0;
            }
        }
    }

    /** A hash of the low five bytes of {@code word}: bits 28 and up of the product, which need no shift first. */
    private static int hash(final long word, final int mask) {
        return (int) (word * PRIME >>> 28) & mask;
    }

    /**
     * The number of equal bytes at {@code index} and {@code reference}, reading no further than {@code stop}: one
     * 8-byte comparison for the common short match, then the JDK's vectorized mismatch.
     */
    static int count(final byte[] input, final int index, final int reference, final int stop) {
        if (index + 8 <= stop) {
            final var difference = (long) LONG.get(input, index) ^ (long) LONG.get(input, reference);
            if (difference != 0) {
                return Long.numberOfTrailingZeros(difference) >>> 3;
            }
            final var length = stop - index - 8;
            final var mismatch = Arrays.mismatch(input, index + 8, stop, input, reference + 8, reference + 8 + length);
            return 8 + (mismatch < 0 ? length : mismatch);
        }
        var at = index;
        var from = reference;
        while (at < stop && input[at] == input[from]) {
            at++;
            from++;
        }
        return at - index;
    }

    /** Writes {@code input[anchor, end)} as the final literal run and returns the position after it. */
    static int last(final byte[] input, final int anchor, final int end, final byte[] output,
            final int position) {
        final var remaining = end - anchor;
        final var token = position;
        var op = literal(output, position + 1, token, remaining);
        System.arraycopy(input, anchor, output, op, remaining);
        return op + remaining;
    }

    static void copy(final byte[] input, final int from, final byte[] output, final int to,
            final int length, final int room) {
        if (length <= 32 && room - to - length >= 8 && input.length - from - length >= 8) {
            var i = 0;
            do {
                LONG.set(output, to + i, (long) LONG.get(input, from + i));
                i += 8;
            } while (i < length);
        } else {
            System.arraycopy(input, from, output, to, length);
        }
    }

    static int literal(final byte[] output, final int position, final int token, final int length) {
        output[token] = (byte) ((Math.min(length, 15)) << 4);
        return length >= 15 ? extend(output, position, length - 15) : position;
    }

    static int match(final byte[] output, final int position, final int token, final int length) {
        final var adjusted = length - MIN_MATCH;
        output[token] |= (byte) Math.min(adjusted, 15);
        return adjusted >= 15 ? extend(output, position, adjusted - 15) : position;
    }

    private static int extend(final byte[] output, final int position, final int length) {
        var op = position;
        var left = length;
        while (left >= 255) {
            output[op++] = (byte) 255;
            left -= 255;
        }
        output[op++] = (byte) left;
        return op;
    }
}
