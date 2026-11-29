package com.libdbm.compress.internal;

import java.util.Objects;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Result;

/**
 * The decode boundary every codec's {@link Decompressor} extends: it checks the ranges, caps the capacity at the
 * codec's limit, and converts a {@link Malformed} thrown by {@code decode} into an {@code Err}. Nothing else is
 * caught.
 */
public abstract class BlockDecompressor implements Decompressor {

    private final long limit;

    /**
     * A decompressor whose output never exceeds {@code limit} bytes.
     *
     * @param limit the codec's decode limit
     */
    protected BlockDecompressor(final long limit) {
        this.limit = limit;
    }

    /**
     * The codec's configured decode limit in bytes.
     *
     * @return the limit
     */
    protected final long limit() {
        return limit;
    }

    /**
     * {@link #decompress(byte[], int, int, byte[], int, int)} without the {@code Result}: it checks the ranges, caps
     * the capacity at the limit and decodes, letting a {@link Malformed} through. {@link Blocks} retries on it.
     */
    int checked(final byte[] input, final int offset, final int length, final byte[] output, final int position,
            final int capacity) {
        Objects.checkFromIndexSize(offset, length, input.length);
        Objects.checkFromIndexSize(position, capacity, output.length);
        return decode(input, offset, length, output, position, (int) Math.min(capacity, limit));
    }

    @Override
    public final Result<Integer, ErrorDetails> decompress(final byte[] input, final int offset, final int length,
            final byte[] output, final int position, final int capacity) {
        try {
            return Result.ok(checked(input, offset, length, output, position, capacity));
        } catch (final Malformed error) {
            return Result.fail(error.kind(), error.getMessage());
        }
    }

    /**
     * Decodes {@code input[offset, offset + length)} into {@code output} from {@code position}, writing at most
     * {@code capacity} bytes. The ranges are already checked.
     *
     * @param input the compressed array
     * @param offset the first compressed byte
     * @param length the number of compressed bytes
     * @param output the destination array
     * @param position the index of the first byte written
     * @param capacity the most bytes that may be written
     * @return the number of bytes written
     * @throws Malformed for bad input or output beyond {@code capacity}
     */
    protected abstract int decode(byte[] input, int offset, int length, byte[] output, int position, int capacity);
}
