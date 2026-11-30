package com.libdbm.compress.lz4;

import java.util.Objects;
import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of an {@link LZ4Codec}. Created by {@link #defaults()} and changed with the {@code with} methods; the
 * constructor rejects what the codec would reject.
 *
 * @param format the container: {@link LZ4Format#FRAME} by default
 * @param level 1 (the default) for the fast encoder, 2-9 for high-compression mode
 * @param block the frame's block size in bytes, 1 to 4MB; 4MB by default
 * @param checksum whether frames carry an XXH32 content checksum; true by default
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 * @param buffer the most compressed input a stream decoder buffers; {@link Limits#BUFFER} by default
 * @param verified whether a stream decoder holds each frame's output until its checksum validates; false by default
 */
public record LZ4Options(LZ4Format format, int level, int block, boolean checksum, long limit, long buffer,
        boolean verified) {

    /** The largest frame block size, 4MB. */
    public static final int MAX_BLOCK = 4 * 1024 * 1024;

    /**
     * Options checked against what the codec accepts.
     *
     * @param format the container
     * @param level the compression level, 1-9
     * @param block the frame block size, 1 to {@link #MAX_BLOCK}
     * @param checksum whether frames carry a content checksum
     * @param limit the decode limit, not negative (0 decodes only empty output)
     * @param buffer the stream buffer limit, positive
     * @param verified whether stream output is held until each frame validates
     */
    public LZ4Options {
        Objects.requireNonNull(format, "format");
        Checks.range(level, 1, 9, "level");
        Checks.range(block, 1, MAX_BLOCK, "block");
        Checks.natural(limit, "limit");
        Checks.positive(buffer, "buffer");
    }

    /**
     * The defaults: frame format, level 1, 4MB blocks, content checksums, the default limits, unverified streams.
     *
     * @return the default options
     */
    public static LZ4Options defaults() {
        return new LZ4Options(LZ4Format.FRAME, 1, MAX_BLOCK, true, Limits.DEFAULT, Limits.BUFFER, false);
    }

    /**
     * These options with {@code format}.
     *
     * @param format the container
     * @return the new options
     */
    public LZ4Options withFormat(final LZ4Format format) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }

    /**
     * These options with {@code level}.
     *
     * @param level the compression level, 1-9
     * @return the new options
     */
    public LZ4Options withLevel(final int level) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }

    /**
     * These options with {@code block}.
     *
     * @param block the frame block size
     * @return the new options
     */
    public LZ4Options withBlock(final int block) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }

    /**
     * These options with {@code checksum}.
     *
     * @param checksum whether frames carry a content checksum
     * @return the new options
     */
    public LZ4Options withChecksum(final boolean checksum) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public LZ4Options withLimit(final long limit) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }

    /**
     * These options with {@code buffer}.
     *
     * @param buffer the stream buffer limit
     * @return the new options
     */
    public LZ4Options withBuffer(final long buffer) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }

    /**
     * These options with {@code verified}.
     *
     * @param verified whether stream output is held until each frame validates
     * @return the new options
     */
    public LZ4Options withVerified(final boolean verified) {
        return new LZ4Options(format, level, block, checksum, limit, buffer, verified);
    }
}
