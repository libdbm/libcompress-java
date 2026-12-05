package com.libdbm.compress.hash;

import static com.libdbm.compress.internal.Views.INT;
import static com.libdbm.compress.internal.Views.LONG;

import java.util.Objects;

/**
 * The XXH64 hash, one-shot ({@link #hash(byte[], int, int, long)}) or incremental ({@link #update(byte[], int, int)}
 * then {@link #digest()}), as the Zstd frame checksum uses it (the low 32 bits).
 */
public final class XXH64 {

    private static final long PRIME1 = 0x9E3779B185EBCA87L;
    private static final long PRIME2 = 0xC2B2AE3D27D4EB4FL;
    private static final long PRIME3 = 0x165667B19E3779F9L;
    private static final long PRIME4 = 0x85EBCA77C2B2AE63L;
    private static final long PRIME5 = 0x27D4EB2F165667C5L;

    private final long seed;
    private final byte[] stripe = new byte[32];
    private long v1;
    private long v2;
    private long v3;
    private long v4;
    private int buffered;
    private long total;

    /**
     * An incremental hash with {@code seed}.
     *
     * @param seed the seed
     */
    public XXH64(final long seed) {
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
    public static long hash(final byte[] data, final int offset, final int length, final long seed) {
        Objects.checkFromIndexSize(offset, length, data.length);
        final var end = offset + length;
        var index = offset;
        long h64;
        if (length >= 32) {
            final var limit = end - 32;
            var a = seed + PRIME1 + PRIME2;
            var b = seed + PRIME2;
            var c = seed;
            var d = seed - PRIME1;
            while (index <= limit) {
                a = round(a, (long) LONG.get(data, index));
                b = round(b, (long) LONG.get(data, index + 8));
                c = round(c, (long) LONG.get(data, index + 16));
                d = round(d, (long) LONG.get(data, index + 24));
                index += 32;
            }
            h64 = converge(a, b, c, d);
        } else {
            h64 = seed + PRIME5;
        }
        return finish(h64 + length, data, index, end);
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
            final var count = Math.min(32 - buffered, length);
            System.arraycopy(data, index, stripe, buffered, count);
            buffered += count;
            index += count;
            if (buffered < 32) {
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
        while (end - index >= 32) {
            a = round(a, (long) LONG.get(data, index));
            b = round(b, (long) LONG.get(data, index + 8));
            c = round(c, (long) LONG.get(data, index + 16));
            d = round(d, (long) LONG.get(data, index + 24));
            index += 32;
        }
        v1 = a;
        v2 = b;
        v3 = c;
        v4 = d;
        System.arraycopy(data, index, stripe, 0, end - index);
        buffered = end - index;
    }

    /**
     * The hash of everything added so far.
     *
     * @return the hash
     */
    public long digest() {
        final var h64 = total >= 32 ? converge(v1, v2, v3, v4) : seed + PRIME5;
        return finish(h64 + total, stripe, 0, buffered);
    }

    private void stripe(final byte[] data, final int index) {
        v1 = round(v1, (long) LONG.get(data, index));
        v2 = round(v2, (long) LONG.get(data, index + 8));
        v3 = round(v3, (long) LONG.get(data, index + 16));
        v4 = round(v4, (long) LONG.get(data, index + 24));
    }

    private static long round(final long accumulator, final long input) {
        return Long.rotateLeft(accumulator + input * PRIME2, 31) * PRIME1;
    }

    private static long merge(final long accumulator, final long value) {
        return (accumulator ^ round(0, value)) * PRIME1 + PRIME4;
    }

    private static long converge(final long a, final long b, final long c, final long d) {
        var h64 = Long.rotateLeft(a, 1) + Long.rotateLeft(b, 7) + Long.rotateLeft(c, 12) + Long.rotateLeft(d, 18);
        h64 = merge(h64, a);
        h64 = merge(h64, b);
        h64 = merge(h64, c);
        return merge(h64, d);
    }

    private static long finish(final long start, final byte[] data, final int offset, final int end) {
        var h64 = start;
        var index = offset;
        while (index <= end - 8) {
            h64 ^= round(0, (long) LONG.get(data, index));
            h64 = Long.rotateLeft(h64, 27) * PRIME1 + PRIME4;
            index += 8;
        }
        if (index <= end - 4) {
            h64 ^= Integer.toUnsignedLong((int) INT.get(data, index)) * PRIME1;
            h64 = Long.rotateLeft(h64, 23) * PRIME2 + PRIME3;
            index += 4;
        }
        while (index < end) {
            h64 ^= (data[index] & 0xFF) * PRIME5;
            h64 = Long.rotateLeft(h64, 11) * PRIME1;
            index++;
        }
        h64 ^= h64 >>> 33;
        h64 *= PRIME2;
        h64 ^= h64 >>> 29;
        h64 *= PRIME3;
        h64 ^= h64 >>> 32;
        return h64;
    }
}
