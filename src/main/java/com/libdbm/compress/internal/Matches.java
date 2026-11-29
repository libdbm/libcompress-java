package com.libdbm.compress.internal;

import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;

/** The overlapping match copy of the LZ77 decoders that write into one array: DEFLATE and Zstd. */
public final class Matches {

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
        final var from = op - distance;
        if (distance >= length && length >= 32) {
            System.arraycopy(output, from, output, op, length);
        } else if (distance >= 8 && limit - op >= length + 16) {
            // 16 bytes per step: with a distance of 8 or more, each load reads only bytes already stored.
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                LONG.set(output, op + i + 8, (long) LONG.get(output, from + i + 8));
                i += 16;
            } while (i < length);
        } else if (distance >= 8 && limit - op >= length + 8) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                i += 8;
            } while (i < length);
        } else if (distance >= length) {
            System.arraycopy(output, from, output, op, length);
        } else if (distance > 1 && limit - op >= length + 8) {
            // A short distance: the first 8 bytes one at a time, then 8 at a time from the nearest multiple of the
            // distance at least 8 back, which holds the same bytes and is already written.
            for (var i = 0; i < 8; i++) {
                output[op + i] = output[from + i];
            }
            final var step = distance * ((8 + distance - 1) / distance);
            for (var i = 8; i < length; i += 8) {
                LONG.set(output, op + i, (long) LONG.get(output, op + i - step));
            }
        } else if (distance == 1) {
            Arrays.fill(output, op, op + length, output[from]);
        } else {
            for (var i = 0; i < length; i++) {
                output[op + i] = output[from + i];
            }
        }
        return op + length;
    }
}
