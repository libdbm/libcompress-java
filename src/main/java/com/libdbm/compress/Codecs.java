package com.libdbm.compress;

import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.brotli.BrotliOptions;
import com.libdbm.compress.deflate.DeflateCodec;
import com.libdbm.compress.deflate.DeflateOptions;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.deflate.GZIPOptions;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.lz4.LZ4Options;
import com.libdbm.compress.noop.NoopCodec;
import com.libdbm.compress.snappy.SnappyCodec;
import com.libdbm.compress.snappy.SnappyOptions;
import com.libdbm.compress.zstd.ZSTDCodec;
import com.libdbm.compress.zstd.ZSTDOptions;

/** Creates a codec of a {@link CodecType} with its default options. */
public final class Codecs {

    private Codecs() {
    }

    /**
     * The codec for {@code type}, with the default limit of {@link Limits#DEFAULT}.
     *
     * @param type the codec type
     * @return the codec
     */
    public static Codec create(final CodecType type) {
        return create(type, Limits.DEFAULT);
    }

    /**
     * The codec for {@code type}, whose decoding is capped at {@code limit} bytes: the central place to enforce a
     * tenant or request limit.
     *
     * @param type the codec type
     * @param limit the decode limit in bytes, not negative (0 decodes only empty output); {@link Limits#UNLIMITED}
     *     for trusted input only
     * @return the codec
     */
    public static Codec create(final CodecType type, final long limit) {
        return switch (type) {
            case NOOP -> new NoopCodec(limit);
            case SNAPPY -> new SnappyCodec(SnappyOptions.defaults().withLimit(limit));
            case GZIP -> new GZIPCodec(GZIPOptions.defaults().withLimit(limit));
            case DEFLATE -> new DeflateCodec(DeflateOptions.defaults().withLimit(limit));
            case LZ4 -> new LZ4Codec(LZ4Options.defaults().withLimit(limit));
            case ZSTD -> new ZSTDCodec(ZSTDOptions.defaults().withLimit(limit));
            case BROTLI -> new BrotliCodec(BrotliOptions.defaults().withLimit(limit));
        };
    }
}
