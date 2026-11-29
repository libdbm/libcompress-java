package com.libdbm.compress.snappy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.CompressionException;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Streaming;
import com.libdbm.compress.support.Tools;

/** Snappy framed streams: output equal to the block codec, round trips, structural errors and limits. */
class SnappyStreamTests {

    private static final SnappyCodec FRAMED = new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED));

    @Test
    void testTheStreamStartsWithTheIdentifier() {
        assertArrayEquals(new byte[] {(byte) 0xFF, 6, 0, 0, 's', 'N', 'a', 'P', 'p', 'Y'},
                Streaming.compress(FRAMED, List.of()));
    }

    /** Keeps what it is given, then overwrites the caller's bytes. */
    private static final class Scribbling extends OutputStream {

        private final ByteArrayOutputStream kept = new ByteArrayOutputStream();

        @Override
        public void write(final int value) {
            kept.write(value);
        }

        @Override
        public void write(final byte[] bytes, final int offset, final int length) {
            kept.write(bytes, offset, length);
            Arrays.fill(bytes, offset, offset + length, (byte) 0);
        }
    }

    @Test
    void testASinkThatOverwritesItsInputDoesNotBreakLaterStreams() throws IOException {
        final var sink = new Scribbling();
        try (var stream = FRAMED.output(sink)) {
            stream.write("first".getBytes());
        }
        final var later = Streaming.compress(FRAMED, List.of("second".getBytes()));
        assertArrayEquals("second".getBytes(), FRAMED.decompress(later).value());
        assertArrayEquals("first".getBytes(), FRAMED.decompress(sink.kept.toByteArray()).value());
    }

    @Test
    void testStreamOutputEqualsBlockOutputHoweverWritesAreSplit() {
        final var data = Corpus.read("large/E.coli");
        final var block = FRAMED.compress(data);
        assertArrayEquals(block, Streaming.compress(FRAMED, List.of(data)));
        assertArrayEquals(block, Streaming.compress(FRAMED, Streaming.split(data, 1000)));
        assertArrayEquals(block, Streaming.compress(FRAMED, Streaming.split(data, 65536)));
    }

    @Test
    void testRoundTripsWithOneByteAndLargeReads() throws IOException {
        for (final var data : List.of("Hello, Snappy streaming!".getBytes(), Corpus.read("canterbury/alice29.txt"),
                Arrays.copyOf(Corpus.read("large/E.coli"), 65536), Corpus.random(150_000))) {
            final var compressed = Streaming.compress(FRAMED, Streaming.split(data, 4000));
            assertArrayEquals(data, Streaming.decompress(FRAMED, compressed, 1));
            assertArrayEquals(data, Streaming.decompress(FRAMED, compressed, 1 << 20));
        }
    }

    @Test
    void testHighlyCompressibleStreamsCompressWell() {
        final var data = new byte[1 << 20];
        assertTrue(Streaming.compress(FRAMED, Streaming.split(data, 10_000)).length < data.length / 10);
    }

    @Test
    void testConcatenatedStreamsDecode() throws IOException {
        final var first = Corpus.read("canterbury/fields.c");
        final var second = Corpus.read("canterbury/grammar.lsp");
        final var stream = new ByteArrayOutputStream();
        stream.writeBytes(FRAMED.compress(first));
        stream.writeBytes(FRAMED.compress(second));
        final var expected = new ByteArrayOutputStream();
        expected.writeBytes(first);
        expected.writeBytes(second);
        assertArrayEquals(expected.toByteArray(), Streaming.decompress(FRAMED, stream.toByteArray(), 7));
    }

    @Test
    void testStructuralErrorsFailTheStream() {
        final var valid = FRAMED.compress(Corpus.read("canterbury/fields.c"));
        final var missing = Arrays.copyOfRange(valid, 10, valid.length);
        final var corrupt = valid.clone();
        corrupt[15] ^= 1;
        for (final var data : List.of(missing, corrupt, Arrays.copyOf(valid, valid.length - 1), Corpus.random(100),
                new byte[0])) {
            final var error = assertThrows(CompressionException.class, () -> Streaming.decompress(FRAMED, data, 3));
            assertEquals(Kind.FORMAT, error.details().kind());
        }
    }

    @Test
    void testTheBufferLimitRejectsAnOversizedChunk() {
        final var codec = new SnappyCodec(FRAMED.options().withBuffer(1000));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, FRAMED.compress(Corpus.random(5000)), 1 << 16));
        assertEquals(Kind.LIMIT, error.details().kind());
    }

    @Test
    void testTheLimitIsCumulative() {
        final var codec = new SnappyCodec(FRAMED.options().withLimit(400_000).withChunk(4096));
        final var compressed = Streaming.compress(codec, List.of(new byte[500_000]));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, compressed, 1 << 16));
        assertEquals("limit: decompressed size exceeds the limit of 400000 bytes", error.getMessage());
    }

    /** Serves {@code prefix}, then zeros without end, counting the bytes read. */
    private static final class Endless extends InputStream {

        private final byte[] prefix;
        private long count;

        Endless(final byte[] prefix) {
            this.prefix = prefix;
        }

        @Override
        public int read() {
            final var value = count < prefix.length ? prefix[(int) count] & 0xFF : 0;
            count++;
            return value;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) {
            for (var i = 0; i < length; i++) {
                bytes[offset + i] = count + i < prefix.length ? prefix[(int) (count + i)] : 0;
            }
            count += length;
            return length;
        }
    }

    @Test
    void testAnInvalidChunkHeaderFailsBeforeItsBodyIsRead() {
        final var identifier = Streaming.compress(FRAMED, List.of());
        for (final var type : new int[] {0x02, 0x7F, 0x00, 0x01, 0xFF}) {
            final var prefix = Arrays.copyOf(identifier, identifier.length + 4);
            prefix[identifier.length] = (byte) type;
            prefix[identifier.length + 1] = (byte) 0xFF;
            prefix[identifier.length + 2] = (byte) 0xFF;
            prefix[identifier.length + 3] = (byte) 0xFF;
            final var source = new Endless(prefix);
            final var error = assertThrows(CompressionException.class, () -> {
                try (var stream = FRAMED.input(source)) {
                    stream.readAllBytes();
                }
            }, "type 0x" + Integer.toHexString(type));
            assertEquals(Kind.FORMAT, error.details().kind(), "type 0x" + Integer.toHexString(type));
            assertTrue(source.count <= 1 << 17, "type 0x" + Integer.toHexString(type) + " read " + source.count);
        }
    }

    @Test
    void testALargeSkippableChunkIsSkippedWithoutBufferingIt() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var stream = Streaming.compress(FRAMED, List.of(data));
        final var identifier = Streaming.compress(FRAMED, List.of()).length;
        final var skippable = new byte[4 + (1 << 24) - 1];
        skippable[0] = (byte) 0x80;
        skippable[1] = (byte) 0xFF;
        skippable[2] = (byte) 0xFF;
        skippable[3] = (byte) 0xFF;
        final var framed = new ByteArrayOutputStream();
        framed.write(stream, 0, identifier);
        framed.write(skippable);
        framed.write(stream, identifier, stream.length - identifier);
        final var codec = new SnappyCodec(FRAMED.options().withBuffer(1 << 16));
        try (var input = codec.input(new ByteArrayInputStream(framed.toByteArray()))) {
            assertArrayEquals(data, input.readAllBytes());
        }
    }

    @Test
    void testRawHasNoStreams() {
        assertThrows(UnsupportedOperationException.class, () -> new SnappyCodec().input(null));
        assertThrows(UnsupportedOperationException.class, () -> new SnappyCodec().output(null));
    }

    @Test
    void testCorruptStreamsNeverThrowUnexpectedly() {
        final var codec = new SnappyCodec(FRAMED.options().withChunk(2048));
        Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(3000), new byte[0])));
    }

    @Test
    @Tag("interop")
    void testSnzipDecodesStreamedOutput() {
        Tools.require("snzip");
        final var data = Corpus.read("large/E.coli");
        assertArrayEquals(data, Tools.run(Streaming.compress(FRAMED, Streaming.split(data, 12_345)), "snzip", "-d",
                "-c"));
    }
}
