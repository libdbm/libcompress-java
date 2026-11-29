package com.libdbm.compress.deflate;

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
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.CompressionException;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Streaming;
import com.libdbm.compress.support.Tools;

/** GZIP streams: chunking, concatenated members, header parsing, verified mode, limits and {@code gzip} decoding. */
class GZIPStreamTests {

    private static final GZIPCodec CODEC = new GZIPCodec();

    private static byte[] join(final byte[]... parts) {
        final var output = new ByteArrayOutputStream();
        for (final var part : parts) {
            output.writeBytes(part);
        }
        return output.toByteArray();
    }

    @Test
    void testASinkThatOverwritesItsInputDoesNotBreakLaterMembers() throws IOException {
        final var kept = new ByteArrayOutputStream();
        final var sink = new OutputStream() {
            @Override
            public void write(final int value) {
                kept.write(value);
            }

            @Override
            public void write(final byte[] bytes, final int offset, final int length) {
                kept.write(bytes, offset, length);
                Arrays.fill(bytes, offset, offset + length, (byte) 0);
            }
        };
        try (var stream = CODEC.output(sink)) {
            stream.write("first".getBytes());
        }
        assertArrayEquals("first".getBytes(), CODEC.decompress(kept.toByteArray()).value());
        final var later = Streaming.compress(CODEC, List.of("second".getBytes()));
        assertArrayEquals("second".getBytes(), CODEC.decompress(later).value());
    }

    @Test
    void testALargeWriteReachesTheSinkABlockAtATime() throws IOException {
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
        final var data = Corpus.random(4 << 20);
        try (var stream = CODEC.output(sink)) {
            stream.write(data);
        }
        assertTrue(largest[0] < 1 << 17, "largest sink write " + largest[0]);
        assertArrayEquals(data, CODEC.decompress(kept.toByteArray()).value());
    }

    @Test
    void testOutputDoesNotDependOnHowWritesAreSplit() {
        final var data = Corpus.read("large/E.coli");
        final var whole = Streaming.compress(CODEC, List.of(data));
        assertArrayEquals(whole, Streaming.compress(CODEC, Streaming.split(data, 1000)));
        assertArrayEquals(whole, Streaming.compress(CODEC, Streaming.split(data, 65535 + 258)));
    }

    @Test
    void testTheOutputIsOneMemberEveryDecoderReads() throws IOException {
        final var data = Corpus.read("large/world192.txt");
        final var member = Streaming.compress(CODEC, Streaming.split(data, 10_000));
        assertArrayEquals(data, CODEC.decompress(member).value());
        assertArrayEquals(data, Streaming.decompress(CODEC, member, 1 << 16));
        assertArrayEquals(new byte[] {0x1F, (byte) 0x8B}, Arrays.copyOf(member, 2));
    }

    @Test
    void testCrossChunkHistoryCompressesRepeatedChunksWell() {
        final var block = Corpus.random(8192, 3);
        final var compressed = Streaming.compress(CODEC, Collections.nCopies(8, block));
        assertTrue(compressed.length < Streaming.compress(CODEC, List.of(block)).length * 2);
    }

    @Test
    void testAnEmptyStreamRoundTrips() throws IOException {
        final var member = Streaming.compress(CODEC, List.of());
        assertEquals(0, CODEC.decompress(member).value().length);
        assertEquals(0, Streaming.decompress(CODEC, member, 1).length);
    }

    @Test
    void testAnyChunkingDecodesLikeTheBlockDecoder() throws IOException {
        for (final var name : List.of("canterbury/alice29.txt", "kppkn.gtb", "random.bin", "zeros.bin", "html")) {
            final var member = CODEC.compress(Corpus.read(name));
            final var expected = CODEC.decompress(member).value();
            for (final var size : new int[] {1, 7, 4096, 1 << 20}) {
                assertArrayEquals(expected, Streaming.decompress(CODEC, member, size), name + " in " + size);
            }
        }
    }

    @Test
    void testZlibStoredAndHuffmanOnlyMembersStreamDecode() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var level : new int[] {0, 1, 9}) {
            final var deflate = DeflateDecodeTests.zlib(data, level);
            final var member = join(new byte[] {0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, 3}, deflate,
                    Arrays.copyOfRange(CODEC.compress(data), CODEC.compress(data).length - 8,
                            CODEC.compress(data).length));
            assertArrayEquals(data, Streaming.decompress(CODEC, member, 333), "level " + level);
        }
    }

    @Test
    void testStoredBlocksAfterCompressedBlocksStreamDecode() throws IOException {
        final var text = Corpus.read("canterbury/alice29.txt");
        final var deflater = new Deflater(6, true);
        final var deflate = new ByteArrayOutputStream();
        final var data = new ByteArrayOutputStream();
        final var buffer = new byte[65536];
        for (var part = 0; part < 6; part++) {
            // Each change of level ends the block, so compressed and stored blocks alternate.
            final var chunk = part % 2 == 0 ? Arrays.copyOf(text, 20_000 + part) : Corpus.random(30_000 + part);
            deflater.setLevel(part % 2 == 0 ? 6 : 0);
            deflater.setInput(chunk);
            while (!deflater.needsInput()) {
                deflate.write(buffer, 0, deflater.deflate(buffer));
            }
            data.writeBytes(chunk);
        }
        deflater.finish();
        while (!deflater.finished()) {
            deflate.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        final var original = data.toByteArray();
        final var crc = new CRC32();
        crc.update(original);
        final var trailer = new byte[8];
        for (var i = 0; i < 4; i++) {
            trailer[i] = (byte) (crc.getValue() >>> (8 * i));
            trailer[4 + i] = (byte) (original.length >>> (8 * i));
        }
        final var member = join(new byte[] {0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, 3}, deflate.toByteArray(),
                trailer);
        assertArrayEquals(original, CODEC.decompress(member).value());
        for (final var size : new int[] {333, 4096, 1 << 20}) {
            assertArrayEquals(original, Streaming.decompress(CODEC, member, size), "in " + size);
        }
    }

    @Test
    void testAHeaderWithNameAndCommentParsesAtEverySplit() throws IOException {
        final var named = new GZIPCodec(GZIPOptions.defaults().withFilename("name.txt").withComment("a comment"));
        final var member = named.compress("payload".getBytes());
        for (var size = 1; size <= 24; size++) {
            assertArrayEquals("payload".getBytes(), Streaming.decompress(named, member, size), "split " + size);
        }
    }

    @Test
    void testConcatenatedMembersStreamDecode() throws IOException {
        final var first = Corpus.read("canterbury/fields.c");
        final var second = Corpus.read("canterbury/grammar.lsp");
        assertArrayEquals(join(first, second), Streaming.decompress(CODEC, join(CODEC.compress(first),
                Streaming.compress(CODEC, List.of(second))), 5));
    }

    @Test
    void testATruncatedMemberIsRejected() {
        final var member = CODEC.compress(Corpus.read("canterbury/alice29.txt"));
        for (final var cut : new int[] {5, 12, member.length / 2, member.length - 4, member.length - 1}) {
            final var error = assertThrows(CompressionException.class,
                    () -> Streaming.decompress(CODEC, Arrays.copyOf(member, cut), 1));
            assertEquals(Kind.FORMAT, error.details().kind(), "cut " + cut);
        }
    }

    @Test
    void testEmptyInputAndGarbageAreRejected() {
        assertEquals(Kind.FORMAT, assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, new byte[0], 16)).details().kind());
        assertEquals(Kind.FORMAT, assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, Corpus.random(500), 16)).details().kind());
    }

    @Test
    void testVerifiedModeWithholdsACorruptMember() throws IOException {
        final var verified = new GZIPCodec(GZIPOptions.defaults().withVerified(true));
        final var data = Corpus.read("canterbury/alice29.txt");
        final var member = verified.compress(data);
        assertArrayEquals(data, Streaming.decompress(verified, member, 4096));
        member[member.length - 6] ^= 1;
        try (var input = verified.input(new ByteArrayInputStream(member))) {
            final var error = assertThrows(CompressionException.class, () -> input.read(new byte[16]));
            assertEquals(Kind.FORMAT, error.details().kind());
        }
        try (var input = CODEC.input(new ByteArrayInputStream(member))) {
            assertEquals(16, input.read(new byte[16]));
            assertThrows(CompressionException.class, input::readAllBytes);
        }
    }

    @Test
    void testAMemberWithABadCRCReturnsItsBytesBeforeFailing() throws IOException {
        final var data = "hello world".getBytes();
        final var member = CODEC.compress(data);
        member[member.length - 6] ^= 1;
        try (var input = CODEC.input(new ByteArrayInputStream(member))) {
            final var buffer = new byte[64];
            assertEquals(data.length, input.read(buffer));
            assertArrayEquals(data, Arrays.copyOf(buffer, data.length));
            final var error = assertThrows(CompressionException.class, () -> input.read(buffer));
            assertEquals(Kind.FORMAT, error.details().kind());
            assertThrows(CompressionException.class, () -> input.read(buffer));
        }
    }

    @Test
    void testTooManyLengthOrDistanceCodesAreRejected() {
        for (final var pair : new int[][] {{30, 0}, {31, 0}, {0, 30}, {0, 31}}) {
            final var member = join(new byte[] {0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, 3},
                    DeflateDecodeTests.counts(pair[0], pair[1]), new byte[8]);
            final var error = assertThrows(CompressionException.class, () -> Streaming.decompress(CODEC, member, 7));
            assertEquals("format: too many length or distance symbols", error.getMessage(), Arrays.toString(pair));
        }
    }

    @Test
    void testTheLimitIsCumulativeAcrossMembers() {
        final var member = CODEC.compress(new byte[300_000]);
        final var limited = new GZIPCodec(GZIPOptions.defaults().withLimit(400_000));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(limited, join(member, member), 1 << 16));
        assertEquals("limit: decompressed size exceeds the limit of 400000 bytes", error.getMessage());
    }

    @Test
    void testTheBufferLimitCapsAHeaderField() throws IOException {
        final var named = new GZIPCodec(GZIPOptions.defaults().withFilename("x".repeat(5000)));
        final var tight = new GZIPCodec(GZIPOptions.defaults().withBuffer(1000));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(tight, named.compress(new byte[10]), 1 << 16));
        assertEquals(Kind.LIMIT, error.details().kind());

        final var tiny = new GZIPCodec(GZIPOptions.defaults().withBuffer(16));
        final var sixteen = new GZIPCodec(GZIPOptions.defaults().withFilename("0123456789abcdef"));
        final var overflow = assertThrows(CompressionException.class,
                () -> Streaming.decompress(tiny, sixteen.compress(new byte[1]), 1 << 16));
        assertEquals(Kind.LIMIT, overflow.details().kind());

        // A large header parses in O(H) time rather than quadratic.
        final var lengthy = new GZIPCodec(GZIPOptions.defaults().withFilename("a".repeat(200_000)));
        final var payload = "linear-header".getBytes();
        assertArrayEquals(payload, Streaming.decompress(CODEC, lengthy.compress(payload), 1 << 16));
    }

    @Test
    void testCorruptStreamsNeverThrowUnexpectedly() {
        Fuzz.check(CODEC, Limits.DEFAULT, Fuzz.samples(CODEC, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(3000), new byte[0], new byte[80_000])));
    }

    @Test
    @Tag("interop")
    void testGzipDecodesStreamedMembers() {
        Tools.require("gzip");
        for (final var level : new int[] {1, 6, 9}) {
            final var codec = new GZIPCodec(GZIPOptions.defaults().withLevel(level));
            final var data = Corpus.read("large/E.coli");
            assertArrayEquals(data, Tools.run(Streaming.compress(codec, Streaming.split(data, 12_345)), "gzip", "-d",
                    "-c"), "level " + level);
        }
    }

    @Test
    void testAvailableCountsTheDecodedBytesNotYetRead() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        try (var stream = CODEC.input(new ByteArrayInputStream(CODEC.compress(data)))) {
            assertEquals(0, stream.available());
            assertEquals(data[0], (byte) stream.read());
            final var buffered = stream.available();
            assertTrue(buffered > 0, "buffered " + buffered);
            assertEquals(buffered, stream.readNBytes(buffered).length);
        }
    }

    @Test
    void testEmptyInputIsTheSameFromCompressAndAStream() throws IOException {
        final var sink = new ByteArrayOutputStream();
        try (var stream = CODEC.output(sink)) {
            stream.write(new byte[0]);
        }
        assertArrayEquals(CODEC.compress(new byte[0]), sink.toByteArray());
    }

    /** Delivers {@code source} at most {@code size} bytes a read, and throws once, on read number {@code at}. */
    private static final class Flaky extends InputStream {

        private final InputStream source;
        private final int size;
        private final int at;
        private int reads;
        private boolean failed;

        Flaky(final InputStream source, final int size, final int at) {
            this.source = source;
            this.size = size;
            this.at = at;
        }

        @Override
        public int read() throws IOException {
            final var single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) throws IOException {
            if (reads++ == at) {
                failed = true;
                throw new IOException("flaky source");
            }
            return source.read(bytes, offset, Math.min(length, size));
        }
    }

    @Test
    void testASourceFailureStaysFailedOnceTheSourceRecovers() throws IOException {
        final var text = Arrays.copyOf(Corpus.read("canterbury/fields.c"), 4000);
        final var named = new GZIPCodec(GZIPOptions.defaults().withFilename("name.txt").withComment("a comment"));
        final var whole = CODEC.compress(text);
        // A named member with Huffman blocks, then a member of stored blocks, so failures land in every structure.
        final var stored = join(new byte[] {0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, 3},
                DeflateDecodeTests.zlib(text, 0), Arrays.copyOfRange(whole, whole.length - 8, whole.length));
        final var compressed = join(named.compress(text), stored);
        final var original = join(text, text);
        for (var at = 0;; at++) {
            final var source = new Flaky(new ByteArrayInputStream(compressed), 5, at);
            final var output = new ByteArrayOutputStream();
            try (var input = CODEC.input(source)) {
                final var buffer = new byte[100];
                while (true) {
                    final int count;
                    try {
                        count = input.read(buffer);
                    } catch (final IOException error) {
                        for (var retry = 0; retry < 4; retry++) {
                            assertThrows(IOException.class, () -> input.read(buffer), "failure at read " + at);
                        }
                        break;
                    }
                    if (count < 0) {
                        break;
                    }
                    output.write(buffer, 0, count);
                }
            }
            final var delivered = output.toByteArray();
            if (!source.failed) {
                assertArrayEquals(original, delivered);
                return;
            }
            assertArrayEquals(Arrays.copyOf(original, delivered.length), delivered, "failure at read " + at);
        }
    }

    @Test
    void testAClosedStreamRejectsReads() throws IOException {
        final var compressed = CODEC.compress(Corpus.read("canterbury/alice29.txt"));
        final var input = CODEC.input(new ByteArrayInputStream(compressed));
        assertTrue(input.read() >= 0);
        assertTrue(input.available() > 0);
        input.close();
        input.close();
        assertEquals(0, input.available());
        assertThrows(IOException.class, input::read);
        assertThrows(IOException.class, () -> input.read(new byte[16], 0, 16));
    }

    @Test
    @Tag("large")
    void testAVerifiedMemberPastTheLargestArrayNamesIt() {
        // One fixed-Huffman block: a literal 0, then 258-byte copies at distance 1, 13 bits each, for 2.1GB of
        // zeros from 13.6MB. Verified mode holds the member whole until its trailer: more than an array holds.
        final var copies = 8_400_000;
        final var member = new ByteArrayOutputStream();
        member.writeBytes(new byte[] {0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, (byte) 0xFF});
        var bits = 0L;
        var count = 0;
        // BFINAL = 1 and BTYPE = 01, then the literal 0 (code 0x30, 8 bits, written most significant bit first).
        bits |= 3L;
        count += 3;
        bits |= (long) Integer.reverse(0x30) >>> 24 << count;
        count += 8;
        for (var i = 0; i <= copies; i++) {
            // Length 258 (code 285: 0xC5, 8 bits, reversed), then distance code 0 (5 zero bits); the last pass writes
            // the end of block (code 256: 7 zero bits) instead.
            if (i < copies) {
                bits |= (long) (Integer.reverse(0xC5) >>> 24) << count;
                count += 13;
            } else {
                count += 7;
            }
            while (count >= 8) {
                member.write((int) bits);
                bits >>>= 8;
                count -= 8;
            }
        }
        member.write((int) bits);
        member.writeBytes(new byte[8]);
        final var codec = new GZIPCodec(GZIPOptions.defaults().withLimit(Limits.UNLIMITED).withVerified(true));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, member.toByteArray(), 1 << 20));
        assertEquals("limit: decompressed size exceeds the largest array of 2147483639 bytes", error.getMessage());
    }
}
