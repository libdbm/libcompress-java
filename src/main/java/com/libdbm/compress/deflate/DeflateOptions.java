package com.libdbm.compress.deflate;

import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of a {@link DeflateCodec}.
 *
 * @param level the compression level, 1-9; 6 by default
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 * @param partial whether a truncated stream decodes to the bytes it holds, as {@link java.util.zip.Inflater} and
 *     zlib give them, rather than failing; false by default
 */
public record DeflateOptions(int level, long limit, boolean partial) {

    /**
     * Options checked against what the codec accepts.
     *
     * @param level the compression level, 1-9
     * @param limit the decode limit, not negative (0 decodes only empty output)
     * @param partial whether a truncated stream decodes to the bytes it holds
     */
    public DeflateOptions {
        Checks.range(level, 1, 9, "level");
        Checks.natural(limit, "limit");
    }

    /**
     * Options that fail on a truncated stream.
     *
     * @param level the compression level, 1-9
     * @param limit the decode limit, not negative (0 decodes only empty output)
     */
    public DeflateOptions(final int level, final long limit) {
        this(level, limit, false);
    }

    /**
     * The defaults: level 6, the default limit, and a truncated stream fails.
     *
     * @return the default options
     */
    public static DeflateOptions defaults() {
        return new DeflateOptions(6, Limits.DEFAULT, false);
    }

    /**
     * These options with {@code level}.
     *
     * @param level the compression level, 1-9
     * @return the new options
     */
    public DeflateOptions withLevel(final int level) {
        return new DeflateOptions(level, limit, partial);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public DeflateOptions withLimit(final long limit) {
        return new DeflateOptions(level, limit, partial);
    }

    /**
     * These options with {@code partial}. A partial decode is {@code Ok} with what a truncated stream holds: the
     * symbols decoded before the input ran out, and the bytes present of a stored block. The caller then needs its own
     * check, such as a record count, that the data is whole.
     *
     * @param partial whether a truncated stream decodes to the bytes it holds
     * @return the new options
     */
    public DeflateOptions withPartial(final boolean partial) {
        return new DeflateOptions(level, limit, partial);
    }
}
