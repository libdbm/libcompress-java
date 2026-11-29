package org.libdbm.compress.zstd.internal;

import static org.libdbm.compress.internal.Views.LONG;

import org.libdbm.compress.internal.Malformed;

/**
 * Reads a Zstd backward bitstream (RFC 8878 section 4.1.4): from the last byte, whose highest set bit is the
 * sentinel, towards the first. It holds a 64-bit window of the bytes at {@code current}, of which {@code consumed}
 * high bits are used; {@link #load()} moves the window down, and {@link #finish()} requires every bit to have been
 * read exactly.
 */
final class BitReader {

    private byte[] data;
    private int start;
    private int end;
    private int current;
    private long value;
    private int consumed;
    private boolean overflow;

    /**
     * Starts reading the stream {@code data[start, end)}.
     *
     * @param data the input
     * @param start the first byte of the stream
     * @param end the end of the stream
     * @throws Malformed for an empty stream or a last byte without a sentinel bit
     */
    void reset(final byte[] data, final int start, final int end) {
        if (end <= start) {
            throw Malformed.format("empty bitstream");
        }
        final var last = data[end - 1] & 0xFF;
        if (last == 0) {
            throw Malformed.format("bitstream sentinel bit not found");
        }
        this.data = data;
        this.start = start;
        this.end = end;
        this.overflow = false;
        this.consumed = 8 - (31 - Integer.numberOfLeadingZeros(last));
        final var size = end - start;
        if (size >= 8) {
            current = end - 8;
        } else {
            current = start;
            consumed += (8 - size) * 8;
        }
        window();
    }

    private void window() {
        if (current + 8 <= end) {
            value = (long) LONG.get(data, current);
        } else {
            var result = 0L;
            for (var i = 0; i < 8 && current + i < end; i++) {
                result |= (long) (data[current + i] & 0xFF) << (8 * i);
            }
            value = result;
        }
    }

    /**
     * Whether more bits were read than the stream holds.
     *
     * @return whether the reader overflowed
     */
    boolean overflow() {
        return overflow;
    }

    /**
     * Moves the window down over the bits consumed so far.
     *
     * @return true when the stream start is reached (or overflowed), so no more reloads are possible
     */
    boolean load() {
        if (consumed > 64) {
            overflow = true;
            return true;
        }
        if (current == start) {
            return true;
        }
        final var bytes = consumed >> 3;
        if (current >= start + 8) {
            if (bytes > 0) {
                current -= bytes;
                window();
            }
            consumed &= 7;
        } else if (current - bytes < start) {
            final var actual = current - start;
            current = start;
            consumed -= actual * 8;
            window();
            return true;
        } else {
            current -= bytes;
            consumed -= bytes * 8;
            window();
        }
        return false;
    }

    /**
     * The next {@code count} bits without consuming them; bits past the stream read as zeros.
     *
     * @param count the number of bits, 0 to 32
     * @return the bits
     */
    int peek(final int count) {
        if (count == 0 || consumed >= 64) {
            return 0;
        }
        return (int) ((value << consumed) >>> (64 - count));
    }

    /**
     * Consumes {@code count} bits.
     *
     * @param count the number of bits
     */
    void skip(final int count) {
        consumed += count;
    }

    /**
     * Reads {@code count} bits.
     *
     * @param count the number of bits, 0 to 32
     * @return the bits
     */
    int read(final int count) {
        final var bits = peek(count);
        consumed += count;
        return bits;
    }

    /**
     * Requires the stream to have been read exactly to its first bit.
     *
     * @throws Malformed when bits remain or too many were read
     */
    void finish() {
        load();
        if (overflow || current != start || consumed != 64) {
            throw Malformed.format("bitstream not fully consumed");
        }
    }

    /**
     * The state as a caller keeping it in locals reads it: the 8-byte window.
     *
     * @return the window
     */
    long bits() {
        return value;
    }

    /**
     * The bits of the window already consumed.
     *
     * @return the count
     */
    int consumed() {
        return consumed;
    }

    /**
     * The position of the window.
     *
     * @return the position
     */
    int current() {
        return current;
    }

    /**
     * The first byte of the stream.
     *
     * @return the position
     */
    int start() {
        return start;
    }

    /**
     * Takes back the state a caller kept in locals.
     *
     * @param current the position of the window
     * @param consumed the bits consumed
     * @param bits the window
     */
    void set(final int current, final int consumed, final long bits) {
        this.current = current;
        this.consumed = consumed;
        this.value = bits;
    }
}
