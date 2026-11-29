package org.libdbm.compress.lz4;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.CompressionException;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Limits;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Streaming;
import org.libdbm.compress.support.Tools;

/** LZ4 frame streams: chunking, linked blocks, verified mode, the buffer and total limits, and {@code lz4} decoding. */
class LZ4StreamTests {

    private static final LZ4Codec CODEC = new LZ4Codec();
    private static final LZ4Codec SMALL = new LZ4Codec(LZ4Options.defaults().withBlock(64 * 1024));

    private static void roundTrip(final LZ4Codec codec, final List<byte[]> chunks) throws IOException {
        final var expected = join(chunks);
        final var compressed = Streaming.compress(codec, chunks);
        assertArrayEquals(expected, Streaming.decompress(codec, compressed, 1 << 16));
        assertArrayEquals(expected, codec.decompress(compressed).value());
    }

    private static byte[] join(final List<byte[]> chunks) {
        final var buffer = ByteBuffer.allocate(chunks.stream().mapToInt(chunk -> chunk.length).sum());
        chunks.forEach(buffer::put);
        return buffer.array();
    }

    @Test
    void testRoundTripsA4MBBlockWithNoMatches() throws IOException {
        final var data = new byte[4 << 20];
        for (var i = 0; i < data.length / 2; i++) {
            final var value = (i * 40503) & 0xFFFF;
            data[2 * i] = (byte) (value >> 8);
            data[2 * i + 1] = (byte) value;
        }
        roundTrip(CODEC, List.of(data));
    }

    @Test
    void testLevel1MatchesReachIntoTheBlockBefore() {
        final var frame = new LZ4Codec(LZ4Options.defaults().withBlock(64 * 1024));
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            final var linked = Streaming.compress(SMALL, Streaming.split(data, 1000)).length;
            final var independent = frame.compress(data).length;
            // The stream's 64K-entry table is sized for large inputs; on files of a few KB the one-shot encoder's
            // smaller table does up to 4% better.
            assertTrue(linked <= independent * 1.05 + 16, name + ": " + linked + " > " + independent);
            if (data.length > 256 * 1024 && independent < data.length * 0.9) {
                assertTrue(linked < independent, name + ": " + linked + " not below " + independent);
            }
        }
    }

    @Test
    void testHonoursTheLevel() throws IOException {
        final var chunks = Streaming.split(Corpus.read("large/world192.txt"), 65536);
        final var fast = Streaming.compress(CODEC, chunks);
        final var high = new LZ4Codec(LZ4Options.defaults().withLevel(9));
        final var compressed = Streaming.compress(high, chunks);
        assertTrue(compressed.length < fast.length * 0.85, compressed.length + " vs " + fast.length);
        roundTrip(high, chunks);
    }

    @Test
    void testOutputDoesNotDependOnHowWritesAreSplit() {
        final var data = Corpus.read("large/world192.txt");
        final var whole = Streaming.compress(SMALL, List.of(data));
        assertArrayEquals(whole, Streaming.compress(SMALL, Streaming.split(data, 1024)));
        assertArrayEquals(whole, Streaming.compress(SMALL, Streaming.split(data, 77_777)));
    }

    @Test
    void testRoundTripsMultiChunkInput() throws IOException {
        final var first = new byte[5000];
        for (var i = 0; i < first.length; i++) {
            first[i] = (byte) i;
        }
        final var third = new byte[9000];
        for (var i = 0; i < third.length; i++) {
            third[i] = (byte) ((i * 7) % 13);
        }
        roundTrip(SMALL, List.of(first, "the quick brown fox ".getBytes(), third));
    }

    @Test
    void testCrossChunkHistoryCompressesRepeatedChunksWell() throws IOException {
        final var block = new byte[8192];
        for (var i = 0; i < block.length; i++) {
            block[i] = (byte) ((i * 31 + 7) % 256);
        }
        final var chunks = Collections.nCopies(8, block);
        final var compressed = Streaming.compress(SMALL, chunks);
        assertTrue(compressed.length < Streaming.compress(SMALL, List.of(block)).length * 4);
        assertArrayEquals(join(chunks), Streaming.decompress(SMALL, compressed, 1 << 16));
    }

    @Test
    void testRoundTripsAnEmptyStream() throws IOException {
        final var compressed = Streaming.compress(CODEC, List.of());
        assertEquals(0, CODEC.decompress(compressed).value().length);
        assertEquals(0, Streaming.decompress(CODEC, compressed, 1 << 16).length);
    }

    @Test
    void testTheFrameUsesLinkedBlocks() {
        final var compressed = Streaming.compress(SMALL, List.of(new byte[20_000]));
        assertEquals(0, compressed[4] & 0x20);
    }

    @Test
    void testOneByteReadsRoundTrip() throws IOException {
        for (final var data : List.of("Hello, LZ4 streaming!".getBytes(), Corpus.read("canterbury/alice29.txt"),
                Corpus.random(150 * 1024))) {
            final var compressed = Streaming.compress(SMALL, List.of(data));
            assertArrayEquals(data, Streaming.decompress(SMALL, compressed, 1));
        }
    }

    @Test
    void testOneByteReadsOfConcatenatedFramesRoundTrip() throws IOException {
        final var first = Corpus.read("canterbury/fields.c");
        final var second = Corpus.read("canterbury/grammar.lsp");
        final var joined = join(List.of(CODEC.compress(first), Streaming.compress(SMALL, List.of(second))));
        assertArrayEquals(join(List.of(first, second)), Streaming.decompress(CODEC, joined, 1));
    }

    @Test
    void testWholeInputAndOneByteDecodingAgree() throws IOException {
        for (final var name : List.of("kppkn.gtb", "geo.protodata", "html")) {
            final var compressed = CODEC.compress(Corpus.read(name));
            assertArrayEquals(CODEC.decompress(compressed).value(), Streaming.decompress(CODEC, compressed, 1), name);
        }
    }

    @Test
    void testATruncatedFrameFailsAtTheEndOfTheStream() {
        final var compressed = CODEC.compress(Corpus.read("canterbury/alice29.txt"));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, Arrays.copyOf(compressed, compressed.length - 3), 1));
        assertEquals(Kind.FORMAT, error.details().kind());
    }

    @Test
    void testAnEmptyStreamIsAnError() {
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, new byte[0], 16));
        assertEquals(Kind.FORMAT, error.details().kind());
    }

    @Test
    void testVerifiedModeRoundTripsAndWithholdsACorruptFrame() throws IOException {
        final var verified = new LZ4Codec(LZ4Options.defaults().withVerified(true).withBlock(64 * 1024));
        final var data = Corpus.read("canterbury/alice29.txt");
        final var compressed = Streaming.compress(verified, List.of(data));
        assertArrayEquals(data, Streaming.decompress(verified, compressed, 4096));
        compressed[compressed.length - 1] ^= 1;
        try (var input = verified.input(new ByteArrayInputStream(compressed))) {
            final var error = assertThrows(CompressionException.class, () -> input.read(new byte[4096]));
            assertEquals("format: content checksum mismatch", error.getMessage());
        }
    }

    @Test
    void testUnverifiedModeEmitsBeforeTheChecksum() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var compressed = Streaming.compress(SMALL, List.of(data));
        compressed[compressed.length - 1] ^= 1;
        try (var input = SMALL.input(new ByteArrayInputStream(compressed))) {
            assertEquals(4096, input.readNBytes(new byte[4096], 0, 4096));
            assertThrows(CompressionException.class, input::readAllBytes);
        }
    }

    @Test
    void testTheBufferLimitRejectsAnOversizedBlock() {
        final var codec = new LZ4Codec(LZ4Options.defaults().withBuffer(1000));
        final var compressed = CODEC.compress(Corpus.random(5000));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, compressed, 1 << 16));
        assertEquals(Kind.LIMIT, error.details().kind());
    }

    @Test
    void testTheBufferLimitCountsOnlyInputWaitingForABlock() throws IOException {
        final var frame = CODEC.compress("small".getBytes());
        final var frames = Collections.nCopies(1000, frame);
        final var codec = new LZ4Codec(LZ4Options.defaults().withBuffer(4096));
        final var expected = join(Collections.nCopies(1000, "small".getBytes()));
        assertArrayEquals(expected, Streaming.decompress(codec, join(frames), 1 << 16));
    }

    @Test
    void testTheLimitIsCumulativeAcrossFrames() {
        final var frame = CODEC.compress(Corpus.random(3000));
        final var codec = new LZ4Codec(LZ4Options.defaults().withLimit(5000));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, join(List.of(frame, frame)), 1 << 16));
        assertEquals("limit: decompressed size exceeds the limit of 5000 bytes", error.getMessage());
    }

    @Test
    void testRandomBytesAreAFormatError() {
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, Corpus.random(1000), 1 << 16));
        assertEquals(Kind.FORMAT, error.details().kind());
    }

    @Test
    void testBlockFormatsHaveNoStreams() {
        for (final var format : List.of(LZ4Format.RAW, LZ4Format.HADOOP)) {
            final var codec = new LZ4Codec(LZ4Options.defaults().withFormat(format));
            assertThrows(UnsupportedOperationException.class, () -> codec.output(null));
            assertThrows(UnsupportedOperationException.class, () -> codec.input(null));
        }
    }

    @Test
    void testUnlimitedBufferDecodesCleanly() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var codec = new LZ4Codec(LZ4Options.defaults().withBuffer(Limits.UNLIMITED));
        final var compressed = Streaming.compress(codec, Streaming.split(data, 4096));
        assertArrayEquals(data, Streaming.decompress(codec, compressed, 4096));
    }

    @Test
    void testCorruptStreamsNeverThrowUnexpectedly() {
        Fuzz.check(SMALL, Limits.DEFAULT, Fuzz.samples(SMALL, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(2000), new byte[0])));
    }

    @Test
    @Tag("interop")
    void testTheLz4ToolDecodesStreamedFrames() {
        Tools.require("lz4");
        for (final var level : new int[] {1, 9}) {
            final var codec = new LZ4Codec(LZ4Options.defaults().withLevel(level).withBlock(64 * 1024));
            final var data = Corpus.read("large/E.coli");
            final var compressed = Streaming.compress(codec, Streaming.split(data, 10_000));
            assertArrayEquals(data, Tools.run(compressed, "lz4", "-d", "-c"), "level " + level);
        }
    }
}
