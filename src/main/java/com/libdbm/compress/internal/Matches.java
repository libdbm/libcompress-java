package com.libdbm.compress.internal;

import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;

/**
 * The overlapping match copy of the LZ77 decoders that write into one array: Brotli, DEFLATE, Snappy and Zstd, and the
 * long overlapping matches of LZ4, which copies its short matches itself.
 */
public final class Matches {

    /** From this length an overlapping match is copied by doubling array copies rather than word by word. */
    private static final int LONG_RUN = 256;

    private Matches() {
    }

    /**
     * Copies a match of {@code length} bytes from {@code distance} back, which may overlap the bytes it writes. The
     * wide copies may write up to 15 bytes past the match, but never at or past {@code limit}.
     *
     * @param output the history and the destination
     * @param op the first byte written
     * @param distance how far back the match starts, at least 1 and at most {@code op}
     * @param length the number of bytes, with room for them before {@code limit}
     * @param limit the end of the bytes that may be written
     * @return the end of the match
     */
    public static int copy(final byte[] output, final int op, final int distance, final int length,
            final int limit) {
        final var stop = op + length;
        if (distance >= 8 && length < LONG_RUN && limit - op >= length + 16) {
            // 16 bytes per step: with a distance of 8 or more, each load reads only bytes already stored.
            final var from = op - distance;
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                LONG.set(output, op + i + 8, (long) LONG.get(output, from + i + 8));
                i += 16;
            } while (i < length);
            return stop;
        }
        if (distance >= length) {
            System.arraycopy(output, op - distance, output, op, length);
            return stop;
        }
        if (length < 32) {
            // A short overlapping match, common in small records: a byte loop costs less than the call to overlap.
            for (var i = op; i < stop; i++) {
                output[i] = output[i - distance];
            }
            return stop;
        }
        overlap(output, op, distance, length, limit);
        return stop;
    }

    /** The rarer matches, kept out of {@link #copy} so that it stays small enough to inline: an overlapping match. */
    private static void overlap(final byte[] output, final int op, final int distance, final int length,
            final int limit) {
        final var from = op - distance;
        final var stop = op + length;
        if (distance == 1) {
            if (length < 64 && limit - op >= length + 8) {
                final var fill = (output[from] & 0xFFL) * 0x0101010101010101L;
                var i = 0;
                do {
                    LONG.set(output, op + i, fill);
                    i += 8;
                } while (i < length);
            } else {
                Arrays.fill(output, op, stop, output[from]);
            }
        } else if (distance > 1 && length >= LONG_RUN) {
            // output[from, op + done) repeats with period distance, so each step copies everything written so far
            // without overlap, and a run of n bytes takes about log n array copies.
            var done = 0;
            while (done < length) {
                final var size = Math.min(length - done, distance + done);
                System.arraycopy(output, from, output, op + done, size);
                done += size;
            }
        } else if (distance >= 8 && limit - op >= length + 8) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                i += 8;
            } while (i < length);
        } else if (distance > 1 && distance < 8 && limit - op >= length + 16) {
            // Short overlap (distance 2..7): seed one period then double the span to >= 16 bytes and copy 16 per step.
            var pos = op;
            var span = distance;
            for (var i = 0; i < span; i++) {
                output[pos + i] = output[from + i];
            }
            pos += span;
            while (pos < stop && span < 16) {
                for (var i = 0; i < span; i++) {
                    output[pos + i] = output[pos - span + i];
                }
                pos += span;
                span <<= 1;
            }
            while (pos < stop) {
                LONG.set(output, pos, (long) LONG.get(output, pos - span));
                LONG.set(output, pos + 8, (long) LONG.get(output, pos - span + 8));
                pos += 16;
            }
        } else {
            for (var i = op; i < stop; i++) {
                output[i] = output[i - distance];
            }
        }
    }
}
