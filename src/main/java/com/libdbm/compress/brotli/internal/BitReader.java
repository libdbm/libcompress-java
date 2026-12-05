package com.libdbm.compress.brotli.internal;

import static com.libdbm.compress.internal.Views.LONG;

/**
 * Reads a Brotli stream least significant bit first (RFC 7932 section 2), with up to 63 bits buffered. Reads of up to
 * 24 bits are supported, the widest field the format has.
 *
 * <p>Running out of input throws {@link Underflow}: the stream reader takes it as a request for more input, and the
 * block decoder as a truncated stream.
 */
final class BitReader {

    /** The signal that the input ended inside a read; preallocated, it carries no stack trace. */
    static final class Underflow extends RuntimeException {

        static final Underflow INSTANCE = new Underflow();

        private static final long serialVersionUID = 1L;

        private Underflow() {
            super("Unexpected end of input", null, false, false);
        }
    }

    final byte[] data;
    final int end;
    int next;
    long hold;
    int count;

    /**
     * A reader of {@code data[offset, end)}.
     *
     * @param data the input
     * @param offset the first byte
     * @param end the end of the input
     */
    BitReader(final byte[] data, final int offset, final int end) {
        this.data = data;
        this.next = offset;
        this.end = end;
    }

    /**
     * Writes back the bit state from a fast loop, clearing any loaded bits above {@code count} so direct reads and
     * {@link #done()} see only buffered bits.
     */
    void sync(final int next, final long hold, final int count) {
        this.next = next;
        this.hold = count == 0 ? 0 : hold & (-1L >>> (64 - count));
        this.count = count;
    }

    /**
     * The bits consumed from the start of the data.
     *
     * @return the bit position
     */
    long position() {
        return (long) next * 8 - count;
    }

    /**
     * Whether every byte has been read and every bit consumed.
     *
     * @return whether the input is spent
     */
    boolean done() {
        return next >= end && count == 0;
    }

    private void fill() {
        if (count < 56 && next + 8 <= end) {
            hold |= (long) LONG.get(data, next) << count;
            final var bytes = (63 - count) >>> 3;
            next += bytes;
            count += bytes << 3;
            hold &= -1L >>> (64 - count);
            return;
        }
        while (count < 56 && next < end) {
            hold |= (long) (data[next++] & 0xFF) << count;
            count += 8;
        }
    }

    /**
     * Reads {@code width} bits, 0 to 24, as an unsigned value.
     *
     * @param width the number of bits
     * @return the value
     * @throws Underflow if the input ends first
     */
    int bits(final int width) {
        if (count < width) {
            fill();
            if (count < width) {
                throw Underflow.INSTANCE;
            }
        }
        final var value = (int) (hold & ((1L << width) - 1));
        hold >>>= width;
        count -= width;
        return value;
    }

    /**
     * The next {@code width} bits, 0 to 24, without consuming them; bits past the end of the input read as zero.
     *
     * @param width the number of bits
     * @return the value
     */
    int peek(final int width) {
        if (count < width) {
            fill();
        }
        return (int) (hold & ((1L << width) - 1));
    }

    /**
     * Consumes {@code width} bits already examined with {@link #peek}.
     *
     * @param width the number of bits
     * @throws Underflow if fewer are buffered
     */
    void skip(final int width) {
        if (count < width) {
            throw Underflow.INSTANCE;
        }
        hold >>>= width;
        count -= width;
    }

    /**
     * Reads one bit.
     *
     * @return the bit
     */
    int bit() {
        return bits(1);
    }

    /**
     * Skips to the next byte boundary and returns the bits skipped, which the format requires to be zero.
     *
     * @return the skipped bits
     */
    int align() {
        return bits(count & 7);
    }

    /**
     * Copies {@code length} bytes to {@code target} from {@code offset}; the reader must be at a byte boundary.
     *
     * @param target the destination
     * @param offset the first byte written
     * @param length the number of bytes
     * @throws Underflow if the input ends first
     */
    void copy(final byte[] target, final int offset, final int length) {
        var at = offset;
        var left = length;
        while (left > 0 && count > 0) {
            target[at++] = (byte) hold;
            hold >>>= 8;
            count -= 8;
            left--;
        }
        if (left > end - next) {
            throw Underflow.INSTANCE;
        }
        System.arraycopy(data, next, target, at, left);
        next += left;
    }

    /**
     * Skips {@code length} bytes; the reader must be at a byte boundary.
     *
     * @param length the number of bytes
     * @throws Underflow if the input ends first
     */
    void discard(final int length) {
        final var buffered = count >> 3;
        if (length <= buffered) {
            hold = length == 8 ? 0 : hold >>> (8 * length);
            count -= 8 * length;
            return;
        }
        final var left = length - buffered;
        if (left > end - next) {
            throw Underflow.INSTANCE;
        }
        hold = 0;
        count = 0;
        next += left;
    }
}
