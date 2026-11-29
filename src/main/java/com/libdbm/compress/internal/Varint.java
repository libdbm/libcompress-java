package com.libdbm.compress.internal;

/** Unsigned little-endian base-128 varints, as Snappy writes its uncompressed length. */
public final class Varint {

    private Varint() {
    }

    /**
     * Writes {@code value} at {@code output[position]}.
     *
     * @param value the value, not negative
     * @param output the destination
     * @param position the first byte written
     * @return the number of bytes written
     */
    public static int write(final long value, final byte[] output, final int position) {
        var remaining = value;
        var op = position;
        while (remaining > 127) {
            output[op++] = (byte) (0x80 | (remaining & 0x7F));
            remaining >>>= 7;
        }
        output[op++] = (byte) remaining;
        return op - position;
    }

    /**
     * Reads a varint of at most {@code most} bytes from {@code input[offset, end)}. The value is returned in the low
     * 56 bits and the byte count in the top 8, so no object is allocated; see {@link #value(long)} and
     * {@link #size(long)}.
     *
     * @param input the source
     * @param offset the first byte
     * @param end the end of the available input
     * @param most the most bytes the varint may use, at most 8
     * @return the packed value and size
     * @throws Malformed for a truncated or overlong varint
     */
    public static long read(final byte[] input, final int offset, final int end, final int most) {
        var value = 0L;
        var count = 0;
        while (true) {
            if (offset + count >= end) {
                throw Malformed.format("incomplete varint at offset " + offset);
            }
            if (count >= most) {
                throw Malformed.format("varint too long at offset " + offset);
            }
            final var current = input[offset + count] & 0xFF;
            value |= (long) (current & 0x7F) << (7 * count);
            count++;
            if ((current & 0x80) == 0) {
                return value | (long) count << 56;
            }
        }
    }

    /**
     * The value of a packed {@link #read(byte[], int, int, int)} result.
     *
     * @param packed the result
     * @return the value
     */
    public static long value(final long packed) {
        return packed & 0x00FF_FFFF_FFFF_FFFFL;
    }

    /**
     * The byte count of a packed {@link #read(byte[], int, int, int)} result.
     *
     * @param packed the result
     * @return the number of bytes the varint used
     */
    public static int size(final long packed) {
        return (int) (packed >>> 56);
    }
}
