package com.libdbm.compress.hash;

import static com.libdbm.compress.internal.Views.INT;

import java.util.Objects;

/**
 * The XXH32 hash, one-shot ({@link #hash(byte[], int, int, int)}) or incremental ({@link #update(byte[], int, int)}
 * then {@link #digest()}), as the LZ4 frame format uses it. The value is the unsigned 32-bit hash in an {@code int}.
 */
public final class XXH32 {

    private static final int PRIME1 = 0x9E3779B1;
    private static final int PRIME2 = 0x85EBCA77;
    private static final int PRIME3 = 0xC2B2AE3D;
    private static final int PRIME4 = 0x27D4EB2F;
    private static final int PRIME5 = 0x165667B1;

    private final int seed;
    private final byte[] stripe = new byte[16];
    private int v1;
    private int v2;
    private int v3;
    private int v4;
    private int buffered;
    private long total;

    /**
     * An incremental hash with {@code seed}.
     *
     * @param seed the seed
     */
    public XXH32(final int seed) {
        this.seed = seed;
        v1 = seed + PRIME1 + PRIME2;
        v2 = seed + PRIME2;
        v3 = seed;
        v4 = seed - PRIME1;
    }

    /**
     * The hash of {@code data[offset, offset + length)}.
     *
     * @param data the bytes
     * @param offset the first byte
     * @param length the number of bytes
     * @param seed the seed
     * @return the hash
     */
    public static int hash(final byte[] data, final int offset, final int length, final int seed) {
        Objects.checkFromIndexSize(offset, length, data.length);
        final var end = offset + length;
        var index = offset;
        int h32;
        if (length >= 16) {
            final var limit = end - 16;
            var a = seed + PRIME1 + PRIME2;
            var b = seed + PRIME2;
            var c = seed;
            var d = seed - PRIME1;
            while (index <= limit) {
                a = round(a, (int) INT.get(data, index));
                b = round(b, (int) INT.get(data, index + 4));
                c = round(c, (int) INT.get(data, index + 8));
                d = round(d, (int) INT.get(data, index + 12));
                index += 16;
            }
            h32 = Integer.rotateLeft(a, 1) + Integer.rotateLeft(b, 7) + Integer.rotateLeft(c, 12)
                    + Integer.rotateLeft(d, 18);
        } else {
            h32 = seed + PRIME5;
        }
        return tail(h32 + length, data, index, end);
    }

    /**
     * Adds {@code data[offset, offset + length)} to the hash.
     *
     * @param data the bytes
     * @param offset the first byte
     * @param length the number of bytes
     */
    public void update(final byte[] data, final int offset, final int length) {
        Objects.checkFromIndexSize(offset, length, data.length);
        var index = offset;
        final var end = offset + length;
        total += length;
        if (buffered > 0) {
            final var count = Math.min(16 - buffered, length);
            System.arraycopy(data, index, stripe, buffered, count);
            buffered += count;
            index += count;
            if (buffered < 16) {
                return;
            }
            stripe(stripe, 0);
            buffered = 0;
        }
        // The accumulators stay in locals across the stripes, written back once.
        var a = v1;
        var b = v2;
        var c = v3;
        var d = v4;
        while (end - index >= 16) {
            a = round(a, (int) INT.get(data, index));
            b = round(b, (int) INT.get(data, index + 4));
            c = round(c, (int) INT.get(data, index + 8));
            d = round(d, (int) INT.get(data, index + 12));
            index += 16;
        }
        v1 = a;
        v2 = b;
        v3 = c;
        v4 = d;
        System.arraycopy(data, index, stripe, 0, end - index);
        buffered = end - index;
    }

    /**
     * The hash of everything added so far. Adding more afterwards continues the same hash.
     *
     * @return the hash
     */
    public int digest() {
        final var h32 = total >= 16
                ? Integer.rotateLeft(v1, 1) + Integer.rotateLeft(v2, 7) + Integer.rotateLeft(v3, 12)
                        + Integer.rotateLeft(v4, 18)
                : seed + PRIME5;
        return tail(h32 + (int) total, stripe, 0, buffered);
    }

    private void stripe(final byte[] data, final int index) {
        v1 = round(v1, (int) INT.get(data, index));
        v2 = round(v2, (int) INT.get(data, index + 4));
        v3 = round(v3, (int) INT.get(data, index + 8));
        v4 = round(v4, (int) INT.get(data, index + 12));
    }

    private static int round(final int accumulator, final int input) {
        return Integer.rotateLeft(accumulator + input * PRIME2, 13) * PRIME1;
    }

    private static int tail(final int start, final byte[] data, final int offset, final int end) {
        var h32 = start;
        var index = offset;
        while (index <= end - 4) {
            h32 = Integer.rotateLeft(h32 + (int) INT.get(data, index) * PRIME3, 17) * PRIME4;
            index += 4;
        }
        while (index < end) {
            h32 = Integer.rotateLeft(h32 + (data[index] & 0xFF) * PRIME5, 11) * PRIME1;
            index++;
        }
        h32 ^= h32 >>> 15;
        h32 *= PRIME2;
        h32 ^= h32 >>> 13;
        h32 *= PRIME3;
        h32 ^= h32 >>> 16;
        return h32;
    }
}
