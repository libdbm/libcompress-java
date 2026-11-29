package org.libdbm.compress;

/**
 * Decompresses into a caller's buffer, reusing its working state across calls. Obtained from
 * {@link Codec#decompressor()}; not thread-safe.
 *
 * <p>Output is bounded by the smaller of the caller's capacity and the codec's limit; exceeding it is
 * {@link Kind#LIMIT}. Ranges outside the arrays are an {@link IndexOutOfBoundsException}. For speed a decoder may
 * write scratch bytes after the returned count, but never beyond the capacity; after a failure, the bytes within the
 * capacity are unspecified.
 */
public interface Decompressor {

    /**
     * Decompresses {@code input[offset, offset + length)} into {@code output[position, position + capacity)}.
     *
     * @param input the compressed array
     * @param offset the first compressed byte
     * @param length the number of compressed bytes
     * @param output the destination array
     * @param position the index of the first byte written
     * @param capacity the most bytes that may be written
     * @return the number of bytes written, or the reason the input could not be decoded
     */
    Result<Integer, ErrorDetails> decompress(byte[] input, int offset, int length, byte[] output, int position,
            int capacity);
}
