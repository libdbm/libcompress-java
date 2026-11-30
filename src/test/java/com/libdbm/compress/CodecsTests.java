package com.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.brotli.BrotliOptions;
import com.libdbm.compress.deflate.DeflateCodec;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.lz4.LZ4Format;
import com.libdbm.compress.lz4.LZ4Options;
import com.libdbm.compress.noop.NoopCodec;
import com.libdbm.compress.snappy.SnappyCodec;
import com.libdbm.compress.snappy.SnappyFormat;
import com.libdbm.compress.snappy.SnappyOptions;
import com.libdbm.compress.zstd.ZSTDCodec;
import com.libdbm.compress.zstd.ZSTDOptions;

/** {@code CodecType.parse} and the codec factory: names, types, streaming capability and limits. */
class CodecsTests {

    @Test
    void testParseIgnoresCase() {
        assertEquals(Optional.of(CodecType.NOOP), CodecType.parse("noop"));
        assertEquals(Optional.of(CodecType.NOOP), CodecType.parse("NOOP"));
        assertEquals(Optional.of(CodecType.NOOP), CodecType.parse("Noop"));
        assertEquals(Optional.of(CodecType.ZSTD), CodecType.parse("zstd"));
        assertEquals(Optional.of(CodecType.BROTLI), CodecType.parse("brotli"));
    }

    @Test
    void testParseOfAnUnknownNameIsEmpty() {
        assertEquals(Optional.empty(), CodecType.parse("lzo"));
        assertEquals(Optional.empty(), CodecType.parse("noopp"));
        assertEquals(Optional.empty(), CodecType.parse(""));
    }

    @Test
    void testEveryCodecNameRoundTripsThroughParse() {
        for (final var type : CodecType.values()) {
            assertEquals(Optional.of(type), CodecType.parse(Codecs.create(type).name()));
        }
    }

    @Test
    void testCreateReturnsTheCodecForTheType() {
        assertInstanceOf(NoopCodec.class, Codecs.create(CodecType.NOOP));
        assertInstanceOf(LZ4Codec.class, Codecs.create(CodecType.LZ4));
        assertInstanceOf(SnappyCodec.class, Codecs.create(CodecType.SNAPPY));
        assertInstanceOf(GZIPCodec.class, Codecs.create(CodecType.GZIP));
        assertInstanceOf(DeflateCodec.class, Codecs.create(CodecType.DEFLATE));
        assertInstanceOf(ZSTDCodec.class, Codecs.create(CodecType.ZSTD));
        assertInstanceOf(BrotliCodec.class, Codecs.create(CodecType.BROTLI));
        assertEquals(BrotliOptions.defaults().withLimit(8),
                ((BrotliCodec) Codecs.create(CodecType.BROTLI, 8)).options());
        assertEquals(ZSTDOptions.defaults().withLimit(8), ((ZSTDCodec) Codecs.create(CodecType.ZSTD, 8)).options());
        assertEquals(LZ4Options.defaults().withLimit(8), ((LZ4Codec) Codecs.create(CodecType.LZ4, 8)).options());
    }

    @Test
    void testStreamingCapabilityMatchesFormat() {
        assertTrue(Codecs.create(CodecType.NOOP).streaming());
        assertTrue(Codecs.create(CodecType.GZIP).streaming());
        assertTrue(Codecs.create(CodecType.LZ4).streaming());
        assertTrue(Codecs.create(CodecType.ZSTD).streaming());
        assertTrue(Codecs.create(CodecType.BROTLI).streaming());
        assertTrue(new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED)).streaming());
        assertFalse(Codecs.create(CodecType.DEFLATE).streaming());
        assertFalse(Codecs.create(CodecType.SNAPPY).streaming());
        assertFalse(new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW)).streaming());
        assertFalse(new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.HADOOP)).streaming());
    }

    @Test
    void testCreateWithALimitEnforcesIt() {
        final var codec = Codecs.create(CodecType.NOOP, 8);
        assertEquals(Kind.LIMIT, codec.decompress(new byte[9]).error().kind());
        assertEquals(8, codec.decompress(new byte[8]).value().length);
    }

    @Test
    void testCreateWithAnInvalidLimitFailsFast() {
        assertThrows(IllegalArgumentException.class, () -> Codecs.create(CodecType.NOOP, -1));
    }

    @Test
    void testALimitOfZeroDecodesOnlyEmptyOutput() throws IOException {
        final var data = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
        for (final var type : CodecType.values()) {
            final var codec = Codecs.create(type, 0);
            final var empty = Codecs.create(type).compress(new byte[0]);
            final var full = Codecs.create(type).compress(data);
            assertEquals(0, codec.decompress(empty).value().length, type.name());
            assertEquals(0, codec.decompress(empty, 0).value().length, type.name());
            assertEquals(Kind.LIMIT, codec.decompress(full).error().kind(), type.name());
            if (codec.streaming()) {
                try (var input = codec.input(new ByteArrayInputStream(empty))) {
                    assertEquals(-1, input.read(), type.name());
                }
                try (var input = codec.input(new ByteArrayInputStream(full))) {
                    assertThrows(CompressionException.class, input::readAllBytes, type.name());
                }
            }
        }
    }

    @Test
    void testTheDefaultLimitIs256MB() {
        assertEquals(256L * 1024 * 1024, Limits.DEFAULT);
        assertEquals(64L * 1024 * 1024, Limits.BUFFER);
    }
}
