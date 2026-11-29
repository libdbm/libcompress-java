package com.libdbm.compress;

/**
 * Compresses into a caller's buffer, reusing its working state (hash tables, chains) across calls. Obtained from
 * {@link Codec#compressor()}; not thread-safe.
 *
 * <p>Compression cannot fail on valid arguments, so it returns the compressed size directly. The output must have
 * room for {@link Codec#bound(int)} bytes; a smaller one is an {@link IndexOutOfBoundsException}.
 */
public interface Compressor {

    /**
     * Compresses {@code input[offset, offset + length)} into {@code output} at {@code position}.
     *
     * @param input the source array
     * @param offset the first source byte
     * @param length the number of source bytes
     * @param output the destination array, with {@link Codec#bound(int)} bytes of room from {@code position}
     * @param position the index of the first byte written
     * @return the number of bytes written
     */
    int compress(byte[] input, int offset, int length, byte[] output, int position);
}
