package com.libdbm.compress.internal;

import java.util.Objects;
import com.libdbm.compress.Compressor;

/**
 * A {@link Compressor} whose encoder works on {@code byte[]}: it checks the ranges against the encoder's bound.
 */
public abstract class ArrayCompressor implements Compressor {

    /** A compressor. */
    protected ArrayCompressor() {
    }

    @Override
    public final int compress(final byte[] input, final int offset, final int length, final byte[] output,
            final int position) {
        Objects.checkFromIndexSize(offset, length, input.length);
        Objects.checkFromIndexSize(position, room(length), output.length);
        return encode(input, offset, length, output, position);
    }

    /**
     * The output room the encoder needs for {@code length} input bytes: the codec's bound.
     *
     * @param length the input length
     * @return the bound
     */
    protected abstract int room(int length);

    /**
     * Encodes {@code input[offset, offset + length)} into {@code output} from {@code position}, writing at most
     * {@link #room(int)} bytes. The ranges are already checked.
     *
     * @param input the source array
     * @param offset the first source byte
     * @param length the number of source bytes
     * @param output the destination array
     * @param position the index of the first byte written
     * @return the number of bytes written
     */
    protected abstract int encode(byte[] input, int offset, int length, byte[] output, int position);
}
