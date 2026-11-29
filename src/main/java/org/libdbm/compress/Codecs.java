package org.libdbm.compress;

import org.libdbm.compress.brotli.BrotliCodec;
import org.libdbm.compress.brotli.BrotliOptions;
import org.libdbm.compress.deflate.DeflateCodec;
import org.libdbm.compress.deflate.DeflateOptions;
import org.libdbm.compress.deflate.GZIPCodec;
import org.libdbm.compress.deflate.GZIPOptions;
import org.libdbm.compress.lz4.LZ4Codec;
import org.libdbm.compress.lz4.LZ4Options;
import org.libdbm.compress.noop.NoopCodec;
import org.libdbm.compress.snappy.SnappyCodec;
import org.libdbm.compress.snappy.SnappyOptions;
import org.libdbm.compress.zstd.ZSTDCodec;
import org.libdbm.compress.zstd.ZSTDOptions;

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
     * @param limit the decode limit in bytes, positive; {@link Limits#UNLIMITED} for trusted input only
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
