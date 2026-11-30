package com.libdbm.compress.deflate;

import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of a {@link GZIPCodec}. {@code mtime} defaults to 0 so the output depends only on the input.
 *
 * @param level the compression level, 1-9; 6 by default
 * @param filename the original file name written in the header, or null (the default); written as UTF-8, where RFC
 *     1952 specifies ISO 8859-1, so a name outside ASCII reads differently in a reader that follows the RFC
 * @param comment the comment written in the header, or null (the default); UTF-8 as {@code filename} is
 * @param mtime the modification time written in the header, 0 to 2^32 - 1; 0 by default
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 * @param buffer the most compressed input a stream decoder buffers; {@link Limits#BUFFER} by default
 * @param verified whether a stream decoder holds each member's output until its trailer validates; false by default
 */
public record GZIPOptions(int level, String filename, String comment, long mtime, long limit, long buffer,
        boolean verified) {

    /**
     * Options checked against what the codec accepts.
     *
     * @param level the compression level, 1-9
     * @param filename the file name, without a NUL, or null
     * @param comment the comment, without a NUL, or null
     * @param mtime the modification time, 0 to 2^32 - 1
     * @param limit the decode limit, not negative (0 decodes only empty output)
     * @param buffer the stream buffer limit, positive
     * @param verified whether stream output is held until each member validates
     */
    public GZIPOptions {
        Checks.range(level, 1, 9, "level");
        if (mtime < 0 || mtime > 0xFFFFFFFFL) {
            throw new IllegalArgumentException("Mtime must be between 0 and 4294967295: " + mtime);
        }
        if (filename != null && filename.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Filename must not contain a NUL");
        }
        if (comment != null && comment.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Comment must not contain a NUL");
        }
        Checks.natural(limit, "limit");
        Checks.positive(buffer, "buffer");
    }

    /**
     * The defaults: level 6, no file name or comment, mtime 0, the default limits, unverified streams.
     *
     * @return the default options
     */
    public static GZIPOptions defaults() {
        return new GZIPOptions(6, null, null, 0, Limits.DEFAULT, Limits.BUFFER, false);
    }

    /**
     * These options with {@code level}.
     *
     * @param level the compression level, 1-9
     * @return the new options
     */
    public GZIPOptions withLevel(final int level) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }

    /**
     * These options with {@code filename}.
     *
     * @param filename the file name, or null
     * @return the new options
     */
    public GZIPOptions withFilename(final String filename) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }

    /**
     * These options with {@code comment}.
     *
     * @param comment the comment, or null
     * @return the new options
     */
    public GZIPOptions withComment(final String comment) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }

    /**
     * These options with {@code mtime}.
     *
     * @param mtime the modification time
     * @return the new options
     */
    public GZIPOptions withMtime(final long mtime) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public GZIPOptions withLimit(final long limit) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }

    /**
     * These options with {@code buffer}.
     *
     * @param buffer the stream buffer limit
     * @return the new options
     */
    public GZIPOptions withBuffer(final long buffer) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }

    /**
     * These options with {@code verified}.
     *
     * @param verified whether stream output is held until each member validates
     * @return the new options
     */
    public GZIPOptions withVerified(final boolean verified) {
        return new GZIPOptions(level, filename, comment, mtime, limit, buffer, verified);
    }
}
