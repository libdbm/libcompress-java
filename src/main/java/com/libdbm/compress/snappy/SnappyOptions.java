package com.libdbm.compress.snappy;

import java.util.Objects;
import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of a {@link SnappyCodec}. Snappy has no levels, and its framed chunks are checksummed independently, so
 * there is no {@code verified} mode.
 *
 * @param format the container: {@link SnappyFormat#RAW} by default
 * @param chunk the uncompressed bytes per framed chunk, 1 to 64KB; 64KB by default
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 * @param buffer the most compressed input a stream decoder buffers; {@link Limits#BUFFER} by default
 */
public record SnappyOptions(SnappyFormat format, int chunk, long limit, long buffer) {

    /** The largest framed chunk, 64KB. */
    public static final int MAX_CHUNK = 65536;

    /**
     * Options checked against what the codec accepts.
     *
     * @param format the container
     * @param chunk the framed chunk size, 1 to {@link #MAX_CHUNK}
     * @param limit the decode limit, not negative (0 decodes only empty output)
     * @param buffer the stream buffer limit, positive
     */
    public SnappyOptions {
        Objects.requireNonNull(format, "format");
        Checks.range(chunk, 1, MAX_CHUNK, "chunk");
        Checks.natural(limit, "limit");
        Checks.positive(buffer, "buffer");
    }

    /**
     * The defaults: raw format, 64KB chunks, the default limits.
     *
     * @return the default options
     */
    public static SnappyOptions defaults() {
        return new SnappyOptions(SnappyFormat.RAW, MAX_CHUNK, Limits.DEFAULT, Limits.BUFFER);
    }

    /**
     * These options with {@code format}.
     *
     * @param format the container
     * @return the new options
     */
    public SnappyOptions withFormat(final SnappyFormat format) {
        return new SnappyOptions(format, chunk, limit, buffer);
    }

    /**
     * These options with {@code chunk}.
     *
     * @param chunk the framed chunk size
     * @return the new options
     */
    public SnappyOptions withChunk(final int chunk) {
        return new SnappyOptions(format, chunk, limit, buffer);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public SnappyOptions withLimit(final long limit) {
        return new SnappyOptions(format, chunk, limit, buffer);
    }

    /**
     * These options with {@code buffer}.
     *
     * @param buffer the stream buffer limit
     * @return the new options
     */
    public SnappyOptions withBuffer(final long buffer) {
        return new SnappyOptions(format, chunk, limit, buffer);
    }
}
