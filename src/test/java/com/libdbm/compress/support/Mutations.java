package com.libdbm.compress.support;

import java.util.Arrays;
import java.util.Random;

/**
 * Corrupts valid compressed bytes, from a seed: bit flips, truncation, extension, extreme bytes, extreme 32-bit
 * length fields, and removed or repeated ranges.
 */
public final class Mutations {

    private static final int[] EXTREMES = {0, -1, Integer.MAX_VALUE, Integer.MIN_VALUE, 0xFFFF, 0x10000};

    private final Random random;

    /**
     * Mutations from {@code seed}, so a failure can be reproduced.
     *
     * @param seed the generator seed
     */
    public Mutations(final long seed) {
        this.random = new Random(seed);
    }

    /**
     * A corrupted copy of {@code valid}; {@code valid} is unchanged.
     *
     * @param valid the bytes to corrupt
     * @return the corrupted bytes
     */
    public byte[] next(final byte[] valid) {
        if (valid.length == 0) {
            return extend(valid);
        }
        return switch (random.nextInt(7)) {
            case 0 -> flip(valid);
            case 1 -> Arrays.copyOf(valid, random.nextInt(valid.length));
            case 2 -> extend(valid);
            case 3 -> {
                final var copy = valid.clone();
                copy[random.nextInt(copy.length)] = (byte) new int[] {0x00, 0xFF, 0x7F, 0x80}[random.nextInt(4)];
                yield copy;
            }
            case 4 -> field(valid);
            case 5 -> remove(valid);
            default -> repeat(valid);
        };
    }

    private byte[] flip(final byte[] valid) {
        final var copy = valid.clone();
        for (var flips = 1 + random.nextInt(4); flips > 0; flips--) {
            copy[random.nextInt(copy.length)] ^= (byte) (1 << random.nextInt(8));
        }
        return copy;
    }

    private byte[] extend(final byte[] valid) {
        final var extra = new byte[1 + random.nextInt(64)];
        random.nextBytes(extra);
        final var copy = Arrays.copyOf(valid, valid.length + extra.length);
        System.arraycopy(extra, 0, copy, valid.length, extra.length);
        return copy;
    }

    private byte[] field(final byte[] valid) {
        final var copy = valid.clone();
        final var value = EXTREMES[random.nextInt(EXTREMES.length)];
        final var at = random.nextInt(copy.length);
        final var big = random.nextBoolean();
        for (var i = 0; i < 4 && at + i < copy.length; i++) {
            final var shift = big ? 24 - 8 * i : 8 * i;
            copy[at + i] = (byte) (value >>> shift);
        }
        return copy;
    }

    private byte[] remove(final byte[] valid) {
        final var from = random.nextInt(valid.length);
        final var count = 1 + random.nextInt(Math.min(64, valid.length - from));
        final var copy = new byte[valid.length - count];
        System.arraycopy(valid, 0, copy, 0, from);
        System.arraycopy(valid, from + count, copy, from, valid.length - from - count);
        return copy;
    }

    private byte[] repeat(final byte[] valid) {
        final var from = random.nextInt(valid.length);
        final var count = 1 + random.nextInt(Math.min(64, valid.length - from));
        final var copy = new byte[valid.length + count];
        System.arraycopy(valid, 0, copy, 0, from + count);
        System.arraycopy(valid, from, copy, from + count, valid.length - from);
        return copy;
    }
}
