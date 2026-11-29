package com.libdbm.compress;

import java.util.Arrays;
import java.util.Optional;

/** The codecs {@link Codecs#create(CodecType)} can create. */
public enum CodecType {
    /** No compression: data passes through unchanged. */
    NOOP,

    /** Snappy raw blocks ({@link com.libdbm.compress.snappy.SnappyCodec}). */
    SNAPPY,

    /** GZIP ({@link com.libdbm.compress.deflate.GZIPCodec}). */
    GZIP,

    /** Raw DEFLATE ({@link com.libdbm.compress.deflate.DeflateCodec}). */
    DEFLATE,

    /** LZ4 frames ({@link com.libdbm.compress.lz4.LZ4Codec}). */
    LZ4,

    /** Zstd frames ({@link com.libdbm.compress.zstd.ZSTDCodec}). */
    ZSTD,

    /** Brotli streams ({@link com.libdbm.compress.brotli.BrotliCodec}). */
    BROTLI;

    /**
     * The type whose name is {@code value}, ignoring case, so both {@code "lz4"} and a codec's {@link Codec#name()}
     * ({@code "LZ4"}) parse.
     *
     * @param value the name to parse
     * @return the type, or empty for an unknown name
     */
    public static Optional<CodecType> parse(final String value) {
        return Arrays.stream(values()).filter(type -> type.name().equalsIgnoreCase(value)).findFirst();
    }
}
