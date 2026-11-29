package org.libdbm.compress.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.CompressionException;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Limits;
import org.libdbm.compress.support.Aircompressor;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Streaming;
import org.libdbm.compress.support.Tools;

/** Zstd streams: frame layout, history across blocks, checksums, limits, and decoding by the {@code zstd} tool. */
class ZSTDStreamTests {

    private static final ZSTDCodec CODEC = new ZSTDCodec();

    private static byte[] join(final byte[]... parts) {
        final var output = new ByteArrayOutputStream();
        for (final var part : parts) {
            output.writeBytes(part);
        }
        return output.toByteArray();
    }

    @Test
    void testSmallWritesProduceTheSameFrameAsOneWrite() {
        final var data = Arrays.copyOf(Corpus.read("large/E.coli"), 256 * 1024);
        final var whole = Streaming.compress(CODEC, List.of(data));
        assertArrayEquals(whole, Streaming.compress(CODEC, Streaming.split(data, 64)));
        assertArrayEquals(whole, Streaming.compress(CODEC, Streaming.split(data, 100_000)));
    }

    @Test
    void testStreamedFramesDecodeEveryWay() throws IOException {
        for (final var name : List.of("canterbury/alice29.txt", "large/E.coli", "random.bin", "zeros.bin")) {
            final var data = Corpus.read(name);
            final var frame = Streaming.compress(CODEC, Streaming.split(data, 7777));
            assertArrayEquals(data, CODEC.decompress(frame).value(), name);
            assertArrayEquals(data, Streaming.decompress(CODEC, frame, 1 << 16), name);
            assertArrayEquals(data, Streaming.decompress(CODEC, frame, 1), name);
        }
    }

    @Test
    void testTheFrameDeclaresAWindowAndEndsWithTheLastBlock() {
        final var frame = Streaming.compress(new ZSTDCodec(ZSTDOptions.defaults().withBlock(16 * 1024)),
                List.of(Corpus.read("canterbury/alice29.txt")));
        assertEquals(0, frame[4] & 0x20, "not a single segment");
        assertEquals(10 << 3, frame[5] & 0xFF, "a 1MB window, the least a stream declares");
        final var empty = Streaming.compress(CODEC, List.of());
        assertEquals(0, CODEC.decompress(empty).value().length);
    }

    @Test
    void testAnExactMultipleOfTheBlockSizeEndsWithAnEmptyBlock() throws IOException {
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withBlock(4096));
        final var data = Arrays.copyOf(Corpus.read("canterbury/alice29.txt"), 2 * 4096);
        final var frame = Streaming.compress(codec, List.of(data));
        assertArrayEquals(new byte[] {1, 0, 0}, Arrays.copyOfRange(frame, frame.length - 3, frame.length));
        assertArrayEquals(data, Streaming.decompress(codec, frame, 333));
    }

    @Test
    void testCrossBlockHistoryCompressesRepeatedChunks() {
        final var chunk = Corpus.random(8192, 5);
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withBlock(16 * 1024));
        final var frame = Streaming.compress(codec, List.of(chunk, chunk, chunk, chunk));
        assertTrue(frame.length < 8192 * 2, "frame of " + frame.length);
    }

    @Test
    void testMatchesReachFurtherBackThanTwoBlocks() throws IOException {
        // The repeat is 400KB back, past the 256KB two 128KB blocks hold, within the 1MB window.
        final var chunk = Corpus.random(400_000, 9);
        final var frame = Streaming.compress(CODEC, List.of(chunk, chunk));
        assertTrue(frame.length < 450_000, "frame of " + frame.length);
        final var twice = Arrays.copyOf(chunk, 2 * chunk.length);
        System.arraycopy(chunk, 0, twice, chunk.length, chunk.length);
        assertArrayEquals(twice, Streaming.decompress(CODEC, frame, 65536));
    }

    @Test
    void testTheHistorySlidesThroughALongStream() throws IOException {
        // 4KB blocks over 2.4MB: the buffer slides about 150 times, and each block is decoded against its history.
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withBlock(4096).withValidate(true));
        final var data = Corpus.read("large/world192.txt");
        final var frame = Streaming.compress(codec, Streaming.split(data, 10_000));
        assertArrayEquals(data, Streaming.decompress(codec, frame, 65536));
        assertTrue(frame.length < data.length / 3, "frame of " + frame.length);
    }

    @Test
    void testDecodesConcatenatedAndToolFrames() throws IOException {
        final var first = Corpus.read("canterbury/fields.c");
        final var second = Corpus.read("canterbury/grammar.lsp");
        final var joined = join(CODEC.compress(first), Streaming.compress(CODEC, List.of(second)),
                Aircompressor.ZSTD.compress(first));
        assertArrayEquals(join(first, second, first), Streaming.decompress(CODEC, joined, 9));
    }

    @Test
    void testChecksumsAndVerifiedMode() throws IOException {
        final var verified = new ZSTDCodec(ZSTDOptions.defaults().withChecksum(true).withVerified(true));
        final var data = Corpus.read("canterbury/alice29.txt");
        final var frame = Streaming.compress(verified, List.of(data));
        assertArrayEquals(data, Streaming.decompress(verified, frame, 4096));
        frame[frame.length - 1] ^= 1;
        try (var input = verified.input(new ByteArrayInputStream(frame))) {
            assertEquals(Kind.FORMAT, assertThrows(CompressionException.class, () -> input.read(new byte[8]))
                    .details().kind());
        }
        try (var input = CODEC.input(new ByteArrayInputStream(frame))) {
            assertEquals(8, input.read(new byte[8]));
        }
    }

    @Test
    void testLimitsAndTruncation() {
        final var frame = Streaming.compress(CODEC, List.of(new byte[300_000]));
        final var limited = new ZSTDCodec(ZSTDOptions.defaults().withLimit(400_000));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(limited, join(frame, frame), 1 << 16));
        assertEquals("limit: decompressed size exceeds the limit of 400000 bytes", error.getMessage());
        assertEquals(Kind.FORMAT, assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, Arrays.copyOf(frame, frame.length - 1), 1)).details().kind());
        assertEquals(Kind.FORMAT, assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, new byte[0], 1)).details().kind());
    }

    @Test
    void testAHugeWindowDoesNotAllocateUpFront() throws IOException {
        // A window descriptor of 2^41 bytes exceeds the default 128MB cap (RFC 8878), and when allowed decodes
        // lazily without reserving the window.
        final var frame = new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, (byte) (31 << 3), 0x09, 0x00,
            0x00, 'x'};
        assertEquals(Kind.LIMIT, assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, frame, 1 << 16)).details().kind());
        assertEquals(Kind.LIMIT, CODEC.decompress(frame).error().kind());
        final var wide = new ZSTDCodec(ZSTDOptions.defaults().withWindow(Limits.UNLIMITED));
        assertArrayEquals(new byte[] {'x'}, Streaming.decompress(wide, frame, 1 << 16));
        assertArrayEquals(new byte[] {'x'}, wide.decompress(frame).value());
        final var unlimited = new ZSTDCodec(ZSTDOptions.defaults().withLimit(Limits.UNLIMITED)
                .withWindow(Limits.UNLIMITED));
        assertArrayEquals(new byte[] {'x'}, Streaming.decompress(unlimited, frame, 1 << 16));
    }

    @Test
    void testMultiBlockStreamCompactsHistoryAcrossWindow() throws IOException {
        final var small = new ZSTDCodec(ZSTDOptions.defaults().withBlock(16 * 1024).withChecksum(true));
        final var data = Corpus.read("canterbury/alice29.txt");
        final var compressed = Streaming.compress(small, Streaming.split(data, 4096));
        assertArrayEquals(data, Streaming.decompress(small, compressed, 4096));
        final var verified = new ZSTDCodec(small.options().withVerified(true));
        assertArrayEquals(data, Streaming.decompress(verified, compressed, 4096));
    }

    @Test
    void testCorruptStreamsNeverThrowUnexpectedly() {
        Fuzz.check(CODEC, Limits.DEFAULT, Fuzz.samples(CODEC, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(3000), new byte[0], new byte[200_000])));
    }

    @Test
    @Tag("interop")
    void testTheZstdToolDecodesStreamedFrames() {
        Tools.require("zstd");
        for (final var level : new int[] {1, 3, 19}) {
            final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLevel(level).withChecksum(true));
            final var data = Corpus.read("large/E.coli");
            assertArrayEquals(data, Tools.run(Streaming.compress(codec, Streaming.split(data, 64)), "zstd", "-d",
                    "-c", "-q"), "level " + level);
        }
    }

    @Test
    void testRepeatedBlocksStreamAsRLE() throws IOException {
        // 1MB of zeros is eight RLE blocks of 4 bytes each, as compress writes it, not compressed blocks.
        final var zeros = new byte[1 << 20];
        final var stream = Streaming.compress(CODEC, List.of(zeros));
        assertTrue(stream.length <= 64, "stream of " + stream.length + " bytes");
        assertArrayEquals(zeros, CODEC.decompress(stream).value());
        // Text after RLE blocks still finds matches in the history before them.
        final var text = Corpus.read("canterbury/alice29.txt");
        final var mixed = new byte[(1 << 18) + 2 * text.length];
        System.arraycopy(text, 0, mixed, 0, text.length);
        System.arraycopy(text, 0, mixed, text.length + (1 << 18), text.length);
        final var round = Streaming.compress(CODEC, Streaming.split(mixed, 10_000));
        assertArrayEquals(mixed, CODEC.decompress(round).value());
        final var alone = Streaming.compress(CODEC, List.of(text)).length;
        assertTrue(round.length < alone * 3 / 2, "mixed stream " + round.length);
    }

    @Test
    @Tag("large")
    void testAStreamPastTheLargestArrayDecodesWithNoLimit() throws IOException {
        // A frame with no content size and 50,000 RLE blocks of 128KB: 6.5GB of zeros from 200KB.
        final var blocks = 50_000;
        final var frame = new ByteArrayOutputStream();
        frame.write(new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, 0x38});
        for (var i = 0; i < blocks; i++) {
            final var header = (i == blocks - 1 ? 1 : 0) | 1 << 1 | (128 << 10) << 3;
            frame.write(new byte[] {(byte) header, (byte) (header >>> 8), (byte) (header >>> 16), 0});
        }
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLimit(Limits.UNLIMITED));
        var total = 0L;
        try (var stream = codec.input(new ByteArrayInputStream(frame.toByteArray()))) {
            final var buffer = new byte[1 << 20];
            for (var read = stream.read(buffer); read >= 0; read = stream.read(buffer)) {
                total += read;
            }
        }
        assertEquals((long) blocks << 17, total);
    }

    @Test
    @Tag("large")
    void testAVerifiedFramePastTheLargestArrayNamesIt() {
        // One frame of 2.1GB of RLE blocks, held whole until its end in verified mode: more than an array holds.
        final var blocks = 16_400;
        final var frame = new ByteArrayOutputStream();
        frame.writeBytes(new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, 0x38});
        for (var i = 0; i < blocks; i++) {
            final var header = (i == blocks - 1 ? 1 : 0) | 1 << 1 | (128 << 10) << 3;
            frame.writeBytes(new byte[] {(byte) header, (byte) (header >>> 8), (byte) (header >>> 16), 0});
        }
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLimit(Limits.UNLIMITED).withVerified(true));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, frame.toByteArray(), 1 << 20));
        assertEquals("limit: decompressed size exceeds the largest array of 2147483639 bytes", error.getMessage());
        final var unlimited = new ZSTDCodec(ZSTDOptions.defaults().withLimit(Limits.UNLIMITED));
        final var whole = unlimited.decompress(frame.toByteArray());
        assertEquals("decompressed size exceeds the largest array of 2147483639 bytes", whole.error().message());
    }

    @Test
    void testAnUnlimitedMultiBlockStreamRoundTrips() throws IOException {
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withBlock(4096).withLimit(Limits.UNLIMITED));
        final var data = Corpus.read("canterbury/alice29.txt");
        final var frame = Streaming.compress(codec, List.of(data));
        assertArrayEquals(data, Streaming.decompress(codec, frame, 4096));
    }

    @Test
    void testClosedDecodingStreamRejectsSubsequentReads() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var frame = Streaming.compress(CODEC, List.of(data));
        final var input = CODEC.input(new ByteArrayInputStream(frame));
        assertTrue(input.read() >= 0);
        assertTrue(input.available() > 0);
        input.close();
        assertEquals(0, input.available());
        assertThrows(IOException.class, input::read);
        assertThrows(IOException.class, () -> input.read(new byte[16], 0, 16));
    }
}
