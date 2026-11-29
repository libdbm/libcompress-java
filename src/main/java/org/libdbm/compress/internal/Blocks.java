package org.libdbm.compress.internal;

import java.util.Arrays;
import org.libdbm.compress.Decompressor;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Result;

/**
 * The whole-array decode paths shared by every codec's {@code decompress} methods. Every codec's decompressor is a
 * {@link BlockDecompressor}, whose {@link Malformed} failures say whether a larger buffer could help.
 */
public final class Blocks {

    /** The largest array the JVM allocates reliably. */
    public static final int MAX = Integer.MAX_VALUE - 8;

    private Blocks() {
    }

    /**
     * Decodes {@code input} into a new array of the decoded length. Starts with {@code hint} bytes of capacity and
     * doubles it on {@link Kind#LIMIT} until the output fits or the capacity reaches {@code limit}.
     *
     * @param decompressor the decoder, a {@link BlockDecompressor}
     * @param input the compressed bytes
     * @param limit the codec's decode limit
     * @param hint the expected decoded size, from the format's headers or a guess
     * @return the decoded bytes, or the reason they could not be decoded
     */
    public static Result<byte[], ErrorDetails> grow(final Decompressor decompressor, final byte[] input,
            final long limit, final int hint) {
        final var block = (BlockDecompressor) decompressor;
        final var cap = (int) Math.min(limit, MAX);
        var capacity = Math.min(Math.max(hint, 0), cap);
        while (true) {
            final var output = new byte[capacity];
            try {
                final var count = block.checked(input, 0, input.length, output, 0, capacity);
                return Result.ok(count == capacity ? output : Arrays.copyOf(output, count));
            } catch (final Malformed error) {
                if (error.kind() != Kind.LIMIT) {
                    return Result.fail(error.kind(), error.getMessage());
                }
                if (error.hard()) {
                    // The decoder named the limit that stopped it; no larger buffer can help.
                    return Result.fail(Kind.LIMIT, error.getMessage());
                }
                if (capacity >= cap) {
                    return exceeded(limit, capacity, cap);
                }
            }
            capacity = (int) Math.min(capacity == 0 ? 64 : capacity * 2L, cap);
        }
    }

    /** The failure for output past {@code limit}, or past the largest array when that is what stopped the growth. */
    private static Result<byte[], ErrorDetails> exceeded(final long limit, final int capacity, final int cap) {
        if (capacity >= cap && cap < limit) {
            return Result.fail(Kind.LIMIT, Malformed.largest().getMessage());
        }
        return Result.fail(Kind.LIMIT, Malformed.limit(limit).getMessage());
    }

    /**
     * Decodes {@code input}, which must decode to exactly {@code size} bytes. Output beyond {@code size} is
     * {@link Kind#LIMIT}, as is output beyond {@code limit}; a shorter output is {@link Kind#FORMAT}.
     *
     * @param decompressor the decoder, a {@link BlockDecompressor}
     * @param input the compressed bytes
     * @param size the expected decoded size
     * @param limit the codec's decode limit
     * @return the decoded bytes, or the reason they could not be decoded
     */
    public static Result<byte[], ErrorDetails> exact(final Decompressor decompressor, final byte[] input,
            final int size, final long limit) {
        if (size < 0) {
            throw new IllegalArgumentException("size must not be negative: " + size);
        }
        if (size > MAX && limit > MAX) {
            return Result.fail(Kind.LIMIT, Malformed.largest().getMessage());
        }
        final var capacity = (int) Math.min(size, limit);
        final var output = new byte[capacity];
        final int count;
        try {
            count = ((BlockDecompressor) decompressor).checked(input, 0, input.length, output, 0, capacity);
        } catch (final Malformed error) {
            if (error.kind() != Kind.LIMIT || error.hard()) {
                // A hard limit, such as a window, names what stopped the decoder; the output size did not.
                return Result.fail(error.kind(), error.getMessage());
            }
            return beyond(size, limit);
        }
        if (count != size) {
            return Result.fail(Kind.FORMAT, "decompressed size " + count + " != expected size " + size);
        }
        return Result.ok(output);
    }

    /** The failure for output past the expected {@code size}, or past {@code limit} when that is smaller. */
    private static Result<byte[], ErrorDetails> beyond(final int size, final long limit) {
        return size <= limit
                ? Result.fail(Kind.LIMIT, "decompressed size exceeds the expected size of " + size + " bytes")
                : Result.fail(Kind.LIMIT, Malformed.limit(limit).getMessage());
    }
}
