package com.libdbm.compress.zstd;

import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of a {@link ZSTDCodec}.
 *
 * @param level the compression level, 1-22; 3 by default
 * @param block the most input per block, 1 to 128KB; 128KB by default
 * @param checksum whether frames carry an XXH64 content checksum; false by default
 * @param validate whether each compressed block is decoded before it is written, throwing
 *     {@link IllegalStateException} if it does not round-trip; false by default
 * @param strict whether an encoder failure that would fall back to a raw block throws instead; false by default
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 * @param buffer the most compressed input a stream decoder buffers; {@link Limits#BUFFER} by default
 * @param verified whether a stream decoder holds each frame's output until its checksum validates; false by default
 * @param window the largest frame window size accepted when decoding, in bytes; {@link #MAX_WINDOW} (128MB, RFC 8878)
 *     by default
 */
public record ZSTDOptions(int level, int block, boolean checksum, boolean validate, boolean strict, long limit,
        long buffer, boolean verified, long window) {

    /** The largest block, 128KB. */
    public static final int MAX_BLOCK = 128 * 1024;

    /** The default cap on a decoded frame's window size: 128MB, as RFC 8878 recommends. */
    public static final long MAX_WINDOW = 128L * 1024 * 1024;

    /**
     * Options checked against what the codec accepts.
     *
     * @param level the compression level, 1-22
     * @param block the block size, 1 to {@link #MAX_BLOCK}
     * @param checksum whether frames carry a content checksum
     * @param validate whether compressed blocks are checked by decoding them, throwing when one does not round-trip
     * @param strict whether a raw-block fallback throws
     * @param limit the decode limit, not negative (0 decodes only empty output)
     * @param buffer the stream buffer limit, positive
     * @param verified whether stream output is held until each frame validates
     * @param window the largest frame window size accepted when decoding, positive
     */
    public ZSTDOptions {
        Checks.range(level, 1, 22, "level");
        Checks.range(block, 1, MAX_BLOCK, "block");
        Checks.natural(limit, "limit");
        Checks.positive(buffer, "buffer");
        Checks.positive(window, "window");
    }

    /**
     * The defaults: level 3, 128KB blocks, no checksum, no validation, not strict, the default limits.
     *
     * @return the default options
     */
    public static ZSTDOptions defaults() {
        return new ZSTDOptions(3, MAX_BLOCK, false, false, false, Limits.DEFAULT, Limits.BUFFER, false, MAX_WINDOW);
    }

    /**
     * These options with {@code level}.
     *
     * @param level the compression level, 1-22
     * @return the new options
     */
    public ZSTDOptions withLevel(final int level) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code block}.
     *
     * @param block the block size
     * @return the new options
     */
    public ZSTDOptions withBlock(final int block) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code checksum}.
     *
     * @param checksum whether frames carry a content checksum
     * @return the new options
     */
    public ZSTDOptions withChecksum(final boolean checksum) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code validate}.
     *
     * @param validate whether compressed blocks are checked by decoding them, throwing when one does not round-trip
     * @return the new options
     */
    public ZSTDOptions withValidate(final boolean validate) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code strict}.
     *
     * @param strict whether a raw-block fallback throws
     * @return the new options
     */
    public ZSTDOptions withStrict(final boolean strict) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public ZSTDOptions withLimit(final long limit) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code buffer}.
     *
     * @param buffer the stream buffer limit
     * @return the new options
     */
    public ZSTDOptions withBuffer(final long buffer) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code verified}.
     *
     * @param verified whether stream output is held until each frame validates
     * @return the new options
     */
    public ZSTDOptions withVerified(final boolean verified) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }

    /**
     * These options with {@code window}.
     *
     * @param window the largest frame window size accepted when decoding, positive
     * @return the new options
     */
    public ZSTDOptions withWindow(final long window) {
        return new ZSTDOptions(level, block, checksum, validate, strict, limit, buffer, verified, window);
    }
}
