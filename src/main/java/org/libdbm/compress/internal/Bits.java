package org.libdbm.compress.internal;

import static org.libdbm.compress.internal.Views.INT;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Writes bits least significant first into a growable buffer, as DEFLATE packs them. The buffer is reused:
 * {@link #clear()} starts again.
 */
public final class Bits {

    private byte[] bytes = new byte[1024];
    private int length;
    private long buffer;
    private int count;

    /**
     * Writes the low {@code width} bits of {@code value}.
     *
     * @param value the bits
     * @param width the number of bits, 0 to 32
     */
    public void write(final int value, final int width) {
        buffer |= (value & ((1L << width) - 1)) << count;
        count += width;
        if (count >= 32) {
            if (bytes.length - length < 4) {
                reserve(4);
            }
            INT.set(bytes, length, (int) buffer);
            length += 4;
            buffer >>>= 32;
            count -= 32;
        }
    }

    /** Pads with zero bits to the next byte boundary. */
    public void align() {
        reserve(8);
        while (count > 0) {
            bytes[length++] = (byte) buffer;
            buffer >>>= 8;
            count = Math.max(0, count - 8);
        }
        buffer = 0;
    }

    /**
     * Writes whole bytes; the writer must be byte-aligned.
     *
     * @param data the source
     * @param offset the first byte
     * @param size the number of bytes
     */
    public void copy(final byte[] data, final int offset, final int size) {
        reserve(size);
        System.arraycopy(data, offset, bytes, length, size);
        length += size;
    }

    /**
     * The bytes written so far, padded to a byte boundary.
     *
     * @return the buffer, valid up to {@link #length()}
     */
    public byte[] bytes() {
        align();
        return bytes;
    }

    /**
     * The number of bytes in {@link #bytes()}.
     *
     * @return the length
     */
    public int length() {
        return length;
    }

    /** Empties the writer. */
    public void clear() {
        length = 0;
        buffer = 0;
        count = 0;
    }

    /**
     * Writes the whole bytes so far to {@code sink} and forgets them, keeping any bits of a partial byte: for streams,
     * which emit as blocks complete.
     *
     * @param sink the destination
     * @throws IOException if the sink fails
     */
    public void drain(final OutputStream sink) throws IOException {
        sink.write(bytes, 0, length);
        length = 0;
    }

    private void reserve(final int more) {
        if (bytes.length - length < more) {
            final var need = (long) length + more;
            bytes = Arrays.copyOf(bytes, (int) Math.min(Math.max(bytes.length * 2L, need), Blocks.MAX));
        }
    }
}
