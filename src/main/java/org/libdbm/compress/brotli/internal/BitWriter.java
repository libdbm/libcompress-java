package org.libdbm.compress.brotli.internal;

import java.util.Arrays;
import org.libdbm.compress.internal.Blocks;

/**
 * Writes a Brotli stream least significant bit first (RFC 7932 section 2), holding at most 7 bits between writes.
 */
final class BitWriter {

    private byte[] bytes;
    private int length;
    private int value;
    private int count;

    /**
     * A writer whose buffer starts at {@code capacity} bytes and grows as needed.
     *
     * @param capacity the initial buffer size
     */
    BitWriter(final int capacity) {
        this.bytes = new byte[Math.max(16, capacity)];
    }

    /**
     * The bits written so far.
     *
     * @return the bit position
     */
    long position() {
        return (long) length * 8 + count;
    }

    /**
     * Writes the low {@code width} bits, 0 to 24, of {@code bits}.
     *
     * @param bits the value
     * @param width the number of bits
     */
    void bits(final int bits, final int width) {
        value |= bits << count;
        count += width;
        if (count >= 8) {
            if (length + 4 > bytes.length) {
                grow(4);
            }
            while (count >= 8) {
                bytes[length++] = (byte) value;
                value >>>= 8;
                count -= 8;
            }
        }
    }

    /** Pads with zero bits to the next byte boundary. */
    void align() {
        if (count > 0) {
            bits(0, 8 - count);
        }
    }

    /**
     * Writes {@code data[offset, offset + size)}; the writer must be at a byte boundary.
     *
     * @param data the bytes
     * @param offset the first byte
     * @param size the number of bytes
     */
    void bytes(final byte[] data, final int offset, final int size) {
        if (length + size > bytes.length) {
            grow(size);
        }
        System.arraycopy(data, offset, bytes, length, size);
        length += size;
    }

    /**
     * Discards everything written after bit {@code position}, a value {@link #position()} returned earlier.
     *
     * @param position the bit position to return to
     */
    void rewind(final long position) {
        final var index = (int) (position >>> 3);
        final var bits = (int) (position & 7);
        final var mask = (1 << bits) - 1;
        // The partial byte is still pending when it is the current one.
        value = index < length ? bytes[index] & mask : value & mask;
        length = index;
        count = bits;
    }

    /**
     * The whole bytes written so far; the pending bits stay.
     *
     * @return the number of whole bytes
     */
    int length() {
        return length;
    }

    /**
     * The buffer, valid up to {@link #length()}.
     *
     * @return the buffer
     */
    byte[] buffer() {
        return bytes;
    }

    /** Forgets the whole bytes written so far, keeping the pending bits; the streaming encoder has taken them. */
    void reset() {
        length = 0;
    }

    /** Forgets everything written, pending bits included, keeping the buffer for the next stream. */
    void clear() {
        length = 0;
        value = 0;
        count = 0;
    }

    private void grow(final int size) {
        bytes = Arrays.copyOf(bytes, (int) Math.min(Math.max(bytes.length * 2L, (long) length + size), Blocks.MAX));
    }
}
