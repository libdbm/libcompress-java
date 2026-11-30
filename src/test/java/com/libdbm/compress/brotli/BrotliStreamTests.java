package com.libdbm.compress.brotli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.CompressionException;
import com.libdbm.compress.Kind;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Pages;
import com.libdbm.compress.support.Streaming;
import com.libdbm.compress.support.Tools;

/** The Brotli stream reader: {@link BrotliCodec#input}. */
class BrotliStreamTests {

    private static final BrotliCodec CODEC = new BrotliCodec();

    /** The fixtures the {@code brotli} 1.2.1 tool wrote, relative to the fixture directory. */
    private static List<String> fixtures() throws IOException {
        final var root = Corpus.FIXTURES.resolve("brotli");
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(path -> path.toString().endsWith(".br")).map(path -> root.relativize(path).toString())
                    .sorted().toList();
        }
    }

    private static byte[] expected(final String name) {
        return Corpus.read(name.replaceFirst("\\.q\\d+(\\.w\\d+)?\\.br$", ""));
    }

    @Test
    void testEveryFixtureDecodesThroughEveryReadSize() throws IOException {
        for (final var name : fixtures()) {
            final var expected = expected(name);
            final var compressed = Corpus.fixture("brotli/" + name);
            for (final var size : new int[] {1, 7, 4096, 1 << 20}) {
                assertArrayEquals(expected, Streaming.decompress(CODEC, compressed, size), name + " by " + size);
            }
        }
    }

    @Test
    void testOneByteReadsStayLinear() {
        // Each attempt that runs out of input waits for the buffer to double, so 75KB a byte at a time is quick.
        final var compressed = Corpus.fixture("brotli/artificial/random.txt.q11.br");
        final var expected = expected("artificial/random.txt.q11.br");
        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> assertArrayEquals(expected, Streaming.decompress(CODEC, compressed, 1)));
    }

    @Test
    void testOneByteReadsMatchTheBlockDecoder() throws IOException {
        for (final var name : fixtures()) {
            final var compressed = Corpus.fixture("brotli/" + name);
            try (var input = CODEC.input(new ByteArrayInputStream(compressed))) {
                final var bytes = new byte[expected(name).length];
                var at = 0;
                while (at < bytes.length) {
                    final var value = input.read();
                    assertEquals(true, value >= 0, name + " ended at " + at);
                    bytes[at++] = (byte) value;
                }
                assertEquals(-1, input.read(), name);
                assertArrayEquals(CODEC.decompress(compressed).value(), bytes, name);
            }
        }
    }

    @Test
    void testTruncatedStreamsFail() throws IOException {
        for (final var name : fixtures()) {
            final var compressed = Corpus.fixture("brotli/" + name);
            for (final var cut : new int[] {1, compressed.length / 2, compressed.length - 1}) {
                if (cut == 0 || cut >= compressed.length) {
                    continue;
                }
                final var data = Arrays.copyOf(compressed, cut);
                final var error = assertThrows(CompressionException.class, () -> Streaming.decompress(CODEC, data, 3),
                        name + " cut at " + cut);
                assertEquals(Kind.FORMAT, error.details().kind(), name + " cut at " + cut);
            }
        }
    }

    @Test
    void testAnEmptyStreamAndTrailingBytesFail() {
        final var compressed = Corpus.fixture("brotli/calgary/paper1.q5.br");
        final var trailing = Arrays.copyOf(compressed, compressed.length + 1);
        for (final var data : List.of(new byte[0], trailing)) {
            final var error = assertThrows(CompressionException.class, () -> Streaming.decompress(CODEC, data, 1000));
            assertEquals(Kind.FORMAT, error.details().kind());
        }
    }

    @Test
    void testOutputBeforeAFailureIsReadable() throws IOException {
        // The stream fails only once the meta-blocks decoded before the corruption have been read.
        final var compressed = Corpus.fixture("brotli/html.q1.w10.br");
        final var data = Arrays.copyOf(compressed, compressed.length - 1);
        try (var input = CODEC.input(new ByteArrayInputStream(data))) {
            final var bytes = new byte[1000];
            assertEquals(1000, input.readNBytes(bytes, 0, 1000));
            assertArrayEquals(Arrays.copyOf(expected("html.q1.w10.br"), 1000), bytes);
            assertThrows(CompressionException.class, input::readAllBytes);
        }
    }

    @Test
    void testTheBufferLimitRejectsAnOversizedMetaBlock() {
        final var codec = new BrotliCodec(BrotliOptions.defaults().withBuffer(1000));
        final var compressed = Corpus.fixture("brotli/artificial/random.txt.q11.br");
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, compressed, 1 << 16));
        assertEquals(Kind.LIMIT, error.details().kind());
    }

    @Test
    void testABufferAsLargeAsTheLargestMetaBlockIsEnough() throws IOException {
        // A whole stream fits in its own length of buffer, whatever the read sizes.
        final var compressed = Corpus.fixture("brotli/artificial/random.txt.q11.br");
        final var codec = new BrotliCodec(BrotliOptions.defaults().withBuffer(compressed.length));
        for (final var size : new int[] {1, 1000, 1 << 20}) {
            assertArrayEquals(expected("artificial/random.txt.q11.br"), Streaming.decompress(codec, compressed, size));
        }
    }

    @Test
    void testTheLimitIsCumulative() {
        final var compressed = Corpus.fixture("brotli/canterbury/alice29.txt.q9.w10.br");
        final var limit = expected("canterbury/alice29.txt.q9.w10.br").length - 1;
        final var codec = new BrotliCodec(BrotliOptions.defaults().withLimit(limit));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, compressed, 1 << 16));
        assertEquals("limit: Decompressed size exceeds the limit of " + limit + " bytes", error.getMessage());
    }

    /** Keeps what it is given, then zeros the caller's array. */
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
    void testStreamOutputEqualsBlockOutputHoweverWritesAreSplit() {
        // book1 is three meta-blocks; the window 10 stream drops old input as it goes.
        final var text = Corpus.read("calgary/book1");
        final var random = Corpus.random(600_000);
        for (final var level : new int[] {1, 6, 11}) {
            for (final var window : new int[] {10, 22}) {
                final var codec = new BrotliCodec(BrotliOptions.defaults().withLevel(level).withWindow(window));
                for (final var data : List.of(text, random)) {
                    final var block = codec.compress(data);
                    for (final var size : new int[] {1000, (1 << 18) - 1, 1 << 18, data.length}) {
                        assertArrayEquals(block, Streaming.compress(codec, Streaming.split(data, size)),
                                "level " + level + " window " + window + " writes of " + size);
                    }
                }
            }
        }
    }

    @Test
    void testOneByteWritesEqualBlockOutput() {
        final var data = Corpus.read("canterbury/alice29.txt");
        assertArrayEquals(CODEC.compress(data), Streaming.compress(CODEC, Streaming.split(data, 1)));
    }

    @Test
    void testAnEmptyStreamEqualsBlockOutput() throws IOException {
        final var empty = Streaming.compress(CODEC, List.of());
        assertArrayEquals(CODEC.compress(new byte[0]), empty);
        assertArrayEquals(new byte[0], Streaming.decompress(CODEC, empty, 1));
        assertArrayEquals(empty, Streaming.compress(CODEC, List.of(new byte[0], new byte[0])));
    }

    @Test
    void testASinkThatOverwritesItsInputDoesNotChangeTheStream() {
        // Several meta-blocks, so the writer reuses its buffer after the sink has zeroed it.
        final var data = Corpus.read("calgary/book1");
        final var sink = new Scribbling();
        try (var stream = CODEC.output(sink)) {
            for (final var chunk : Streaming.split(data, 100_000)) {
                stream.write(chunk);
            }
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
        assertArrayEquals(CODEC.compress(data), sink.kept.toByteArray());
    }

    @Test
    void testInputChangedAfterAWriteDoesNotChangeTheStream() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var sink = new ByteArrayOutputStream();
        try (var stream = CODEC.output(sink)) {
            for (final var chunk : Streaming.split(data, 5000)) {
                stream.write(chunk);
                Arrays.fill(chunk, (byte) 0);
            }
        }
        assertArrayEquals(CODEC.compress(data), sink.toByteArray());
    }

    @Test
    void testWritingAfterCloseFails() throws IOException {
        final var stream = CODEC.output(new ByteArrayOutputStream());
        stream.close();
        assertThrows(IOException.class, () -> stream.write(1));
    }

    @Test
    @Tag("interop")
    void testTheBrotliToolDecodesStreamedOutput() {
        Tools.require("brotli");
        for (final var name : List.of("calgary/book1", "large/bible.txt", "html")) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, Tools.run(Streaming.compress(CODEC, Streaming.split(data, 7777)), "brotli", "-d",
                    "-c"), name);
        }
    }

    @Test
    void testCorruptStreamsNeverThrowUnexpectedly() throws IOException {
        // Every single-bit flip of a small stream either decodes or fails with a CompressionException.
        final var compressed = Corpus.fixture("brotli/calgary/paper1.q5.br");
        for (var bit = 0; bit < Math.min(compressed.length * 8, 4000); bit++) {
            final var data = compressed.clone();
            data[bit >> 3] ^= (byte) (1 << (bit & 7));
            try {
                Streaming.decompress(CODEC, data, 997);
            } catch (final CompressionException expected) {
                // A decode failure is an expected outcome.
            }
        }
    }

    @Test
    @Tag("large")
    void testParquetBrotliPagesStream() throws IOException {
        // The two 1 GB pages stream through a window and one meta-block at a time, never held whole.
        final var expected = List.of(new long[] {1_073_741_828, 0x1A7E920CL}, new long[] {15, 0xEAF2B06FL},
                new long[] {1_073_741_840, 0xA47C13C4L}, new long[] {4, 0x99F8B879L}, new long[] {15, 0x63E14F6FL});
        final var pages = Pages.read(Corpus.fixture("parquet/large_string_map.brotli.parquet"));
        final var codec = new BrotliCodec(BrotliOptions.defaults().withLimit(Long.MAX_VALUE));
        final var chunk = new byte[1 << 16];
        for (var i = 0; i < pages.size(); i++) {
            final var crc = new CRC32();
            var length = 0L;
            try (var input = codec.input(new ByteArrayInputStream(pages.get(i).data()))) {
                for (var count = input.read(chunk); count >= 0; count = input.read(chunk)) {
                    crc.update(chunk, 0, count);
                    length += count;
                }
            }
            assertEquals(expected.get(i)[0], length, "page " + i);
            assertEquals(expected.get(i)[1], crc.getValue(), "page " + i);
        }
    }

    @Test
    void testALargeWriteReachesTheSinkAMetaBlockAtATime() throws IOException {
        final var kept = new ByteArrayOutputStream();
        final var largest = new int[1];
        final var sink = new OutputStream() {
            @Override
            public void write(final int value) {
                kept.write(value);
            }

            @Override
            public void write(final byte[] bytes, final int offset, final int length) {
                kept.write(bytes, offset, length);
                largest[0] = Math.max(largest[0], length);
            }
        };
        final var codec = new BrotliCodec();
        final var data = Corpus.random(4 << 20);
        try (var stream = codec.output(sink)) {
            stream.write(data);
        }
        assertTrue(largest[0] < 1 << 19, "largest sink write " + largest[0]);
        assertArrayEquals(codec.compress(data), kept.toByteArray());
    }
}
