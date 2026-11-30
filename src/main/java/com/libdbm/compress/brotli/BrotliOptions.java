package com.libdbm.compress.brotli;

import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of a {@link BrotliCodec}.
 *
 * @param level the encoder's effort, 1-11; 6 by default. Higher levels search harder for matches; they do not
 *     reproduce the reference encoder's ratio at the same quality.
 * @param window the encoder's window bits ({@code WBITS}), 10-24, for a window of {@code (1 << window) - 16} bytes;
 *     22 by default. The encoder reaches back at most 1MB, so streams declare at most 20. Decoding accepts any
 *     window a stream declares.
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 * @param buffer the most compressed bytes a stream reader holds; {@link Limits#BUFFER} by default
 */
public record BrotliOptions(int level, int window, long limit, long buffer) {

    /**
     * Options checked against what the codec accepts.
     *
     * @param level the encoder's effort, 1-11
     * @param window the encoder's window bits, 10-24
     * @param limit the decode limit, not negative (0 decodes only empty output)
     * @param buffer the stream reader's buffer limit, positive
     */
    public BrotliOptions {
        Checks.range(level, 1, 11, "level");
        Checks.range(window, 10, 24, "window");
        Checks.natural(limit, "limit");
        Checks.positive(buffer, "buffer");
    }

    /**
     * The defaults: level 6, window 22 and the default limits.
     *
     * @return the default options
     */
    public static BrotliOptions defaults() {
        return new BrotliOptions(6, 22, Limits.DEFAULT, Limits.BUFFER);
    }

    /**
     * These options with {@code level}.
     *
     * @param level the encoder's effort, 1-11
     * @return the new options
     */
    public BrotliOptions withLevel(final int level) {
        return new BrotliOptions(level, window, limit, buffer);
    }

    /**
     * These options with {@code window}.
     *
     * @param window the encoder's window bits, 10-24
     * @return the new options
     */
    public BrotliOptions withWindow(final int window) {
        return new BrotliOptions(level, window, limit, buffer);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public BrotliOptions withLimit(final long limit) {
        return new BrotliOptions(level, window, limit, buffer);
    }

    /**
     * These options with {@code buffer}.
     *
     * @param buffer the stream reader's buffer limit
     * @return the new options
     */
    public BrotliOptions withBuffer(final long buffer) {
        return new BrotliOptions(level, window, limit, buffer);
    }
}
