package com.libdbm.compress.deflate;

import com.libdbm.compress.Limits;
import com.libdbm.compress.internal.Checks;

/**
 * The options of a {@link DeflateCodec}.
 *
 * @param level the compression level, 1-9; 6 by default
 * @param limit the decode limit in bytes; {@link Limits#DEFAULT} by default
 */
public record DeflateOptions(int level, long limit) {

    /**
     * Options checked against what the codec accepts.
     *
     * @param level the compression level, 1-9
     * @param limit the decode limit, positive
     */
    public DeflateOptions {
        Checks.range(level, 1, 9, "level");
        Checks.positive(limit, "limit");
    }

    /**
     * The defaults: level 6 and the default limit.
     *
     * @return the default options
     */
    public static DeflateOptions defaults() {
        return new DeflateOptions(6, Limits.DEFAULT);
    }

    /**
     * These options with {@code level}.
     *
     * @param level the compression level, 1-9
     * @return the new options
     */
    public DeflateOptions withLevel(final int level) {
        return new DeflateOptions(level, limit);
    }

    /**
     * These options with {@code limit}.
     *
     * @param limit the decode limit
     * @return the new options
     */
    public DeflateOptions withLimit(final long limit) {
        return new DeflateOptions(level, limit);
    }
}
