package org.libdbm.compress.snappy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Limits;
import org.libdbm.compress.snappy.internal.Framed;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Tools;

/**
 * The Snappy framing format: round trips, compression ratios, chunk types, checksums, structural errors, limits,
 * malformed input, and compatibility with {@code snzip}.
 */
class SnappyFramedTests {

    private static final SnappyCodec FRAMED = new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED));
    private static final byte[] IDENTIFIER = {(byte) 0xFF, 6, 0, 0, 's', 'N', 'a', 'P', 'p', 'Y'};

    private static SnappyCodec chunked(final int chunk) {
        return new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED).withChunk(chunk));
    }

    private static void roundTrip(final SnappyCodec codec, final byte[] data, final String label) {
        final var compressed = codec.compress(data);
        assertArrayEquals(data, codec.decompress(compressed).value(), label);
        assertArrayEquals(data, codec.decompress(compressed, data.length).value(), label);
    }

    /** The masked CRC32C the framing format stores for {@code data}. */
    private static int checksum(final byte[] data) {
        final var crc = new CRC32C();
        crc.update(data);
        final var value = (int) crc.getValue();
        return ((value >>> 15) | (value << 17)) + 0xA282EAD8;
    }

    /** A chunk of {@code type} with {@code body} after its 4-byte header. */
    private static byte[] chunk(final int type, final byte[] body) {
        return ByteBuffer.allocate(4 + body.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(type | body.length << 8).put(body).array();
    }

    private static byte[] join(final byte[]... parts) {
        final var output = new ByteArrayOutputStream();
        for (final var part : parts) {
            output.writeBytes(part);
        }
        return output.toByteArray();
    }

    private static byte[] stored(final byte[] data) {
        final var body = ByteBuffer.allocate(4 + data.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(checksum(data)).put(data).array();
        return chunk(0x01, body);
    }

    @Test
    void testFramedOutputStartsWithTheStreamIdentifier() {
        assertArrayEquals(IDENTIFIER, Arrays.copyOf(FRAMED.compress("hello hello hello".getBytes()), 10));
        assertArrayEquals(IDENTIFIER, FRAMED.compress(new byte[0]));
        assertEquals(17, new SnappyCodec().compress("hello hello hello".getBytes())[0]);
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCases() {
        for (final var name : Corpus.names()) {
            roundTrip(FRAMED, Corpus.read(name), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            roundTrip(FRAMED, entry.getValue(), entry.getKey());
        }
    }

    @Test
    void testEveryChunkSizeRoundTrips() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var chunk : new int[] {1, 1024, 4096, 65536}) {
            roundTrip(chunked(chunk), data, "chunk " + chunk);
        }
        roundTrip(FRAMED, Arrays.copyOf(data, 65536), "exactly one chunk");
        roundTrip(FRAMED, Arrays.copyOf(Corpus.read("large/E.coli"), 65536 * 3 + 5), "several chunks");
    }

    @Test
    void testIncompressibleChunksAreStored() {
        final var data = Corpus.random(1000);
        final var compressed = FRAMED.compress(data);
        assertEquals(0x01, compressed[10]);
        assertEquals(10 + 8 + 1000, compressed.length);
    }

    @Test
    void testMeetsTheCompressionRatioFloorsOnTheCorpus() {
        for (final var entry : Map.of("canterbury/alice29.txt", 38.0, "calgary/paper1", 43.0, "large/bible.txt",
                47.0).entrySet()) {
            final var data = Corpus.read(entry.getKey());
            final var savings = (data.length - FRAMED.compress(data).length) * 100.0 / data.length;
            assertTrue(savings >= entry.getValue(), entry.getKey() + ": " + savings + "% below the floor");
        }
    }

    @Test
    void testConcatenatedStreamsAndRepeatedIdentifiersDecode() {
        final var first = "first stream".getBytes();
        final var second = "second stream".getBytes();
        assertArrayEquals(join(first, second), FRAMED.decompress(join(FRAMED.compress(first),
                FRAMED.compress(second))).value());
    }

    @Test
    void testPaddingAndSkippableChunksAreIgnored() {
        final var data = "after the padding".getBytes();
        assertArrayEquals(data, FRAMED.decompress(join(IDENTIFIER, chunk(0xFE, new byte[7]), chunk(0x80,
                new byte[3]), chunk(0xFD, new byte[0]), stored(data))).value());
    }

    @Test
    void testStructuralErrorsAreFormatErrors() {
        final var valid = FRAMED.compress("hello framing".getBytes());
        final var cases = Map.of(
                "invalid identifier", join(chunk(0xFF, "sNaPpX".getBytes()), stored("x".getBytes())),
                "identifier of the wrong length", chunk(0xFF, "sNaPp".getBytes()),
                "missing identifier", stored("x".getBytes()),
                "unskippable reserved chunk", join(IDENTIFIER, chunk(0x02, new byte[4])),
                "truncated chunk header", join(IDENTIFIER, new byte[] {0x00, 0x05}),
                "chunk past the end", Arrays.copyOf(valid, valid.length - 1),
                "only padding", chunk(0xFE, new byte[2]),
                "empty", new byte[0]);
        for (final var entry : cases.entrySet()) {
            final var result = FRAMED.decompress(entry.getValue());
            assertEquals(Kind.FORMAT, result.ok() ? null : result.error().kind(), entry.getKey());
        }
    }

    @Test
    void testNoChunkMayComeBeforeTheStreamIdentifier() {
        final var framed = FRAMED.compress("data".getBytes());
        for (final var type : new int[] {0x00, 0x01, 0xFE, 0x80}) {
            final var data = join(chunk(type, new byte[2]), framed);
            assertEquals(Kind.FORMAT, FRAMED.decompress(data).error().kind(), "type " + type);
        }
    }

    @Test
    void testChecksumsAreVerified() {
        final var compressed = FRAMED.compress("hello hello hello hello hello".getBytes());
        compressed[14] ^= 1;
        final var error = FRAMED.decompress(compressed).error();
        assertEquals(Kind.FORMAT, error.kind());
        assertTrue(error.message().startsWith("checksum mismatch"), error.message());
        final var plain = stored("plain".getBytes());
        plain[5] ^= 1;
        assertEquals(Kind.FORMAT, FRAMED.decompress(join(IDENTIFIER, plain)).error().kind());
    }

    @Test
    void testAChunkOver64KIsAFormatErrorNotALimit() {
        final var big = new byte[65537];
        final var body = ByteBuffer.allocate(4 + big.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(checksum(big)).put(big).array();
        assertEquals(new ErrorDetails(Kind.FORMAT, "uncompressed chunk size 65537 exceeds maximum 65536"),
                FRAMED.decompress(join(IDENTIFIER, chunk(0x01, body))).error());
        final var raw = new SnappyCodec().compress(big);
        final var compressed = ByteBuffer.allocate(4 + raw.length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(checksum(big)).put(raw).array();
        assertEquals(new ErrorDetails(Kind.FORMAT, "compressed chunk decodes to more than 65536 bytes"),
                FRAMED.decompress(join(IDENTIFIER, chunk(0x00, compressed))).error());
        final var small = new SnappyCodec(FRAMED.options().withLimit(1024));
        assertEquals(new ErrorDetails(Kind.FORMAT, "compressed chunk decodes to more than 65536 bytes"),
                small.decompress(join(IDENTIFIER, chunk(0x00, compressed))).error());
    }

    @Test
    void testAFullChunkOfTheLongestLiteralTagsDecodes() throws IOException {
        // 65536 one-byte literals, each with a 4-byte length: 6 bytes a byte, the longest valid body.
        final var data = Corpus.random(Framed.CHUNK);
        final var raw = new ByteArrayOutputStream();
        raw.writeBytes(new byte[] {(byte) 0x80, (byte) 0x80, 0x04});
        for (final var value : data) {
            raw.writeBytes(new byte[] {(byte) 0xFC, 0, 0, 0, 0, value});
        }
        final var body = ByteBuffer.allocate(4 + raw.size()).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(checksum(data)).put(raw.toByteArray()).array();
        final var stream = join(IDENTIFIER, chunk(0x00, body));
        assertArrayEquals(data, FRAMED.decompress(stream).value());
        assertArrayEquals(data, FRAMED.input(new ByteArrayInputStream(stream)).readAllBytes());
        // The bound allows a 5-byte length varint as well; a body past that is rejected before decoding.
        final var over = ByteBuffer.allocate(4 + 5 + 6 * Framed.CHUNK + 1).put(body).array();
        assertEquals(new ErrorDetails(Kind.FORMAT, "compressed chunk size 393226 exceeds maximum 393225"),
                FRAMED.decompress(join(IDENTIFIER, chunk(0x00, over))).error());
    }

    @Test
    void testTheLimitIsCumulativeAcrossChunks() {
        final var compressed = chunked(1000).compress(new byte[5000]);
        final var limited = new SnappyCodec(FRAMED.options().withLimit(4000));
        assertEquals(new ErrorDetails(Kind.LIMIT, "decompressed size exceeds the limit of 4000 bytes"),
                limited.decompress(compressed).error());
    }

    @Test
    void testCorruptStreamsNeverThrow() {
        final var codec = chunked(4096);
        Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(3000), new byte[0], new byte[20_000])));
    }

    @Test
    @Tag("interop")
    void testFramesRoundTripBetweenTheLibraryAndSnzip() {
        Tools.require("snzip");
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, Tools.run(FRAMED.compress(data), "snzip", "-d", "-c"), name);
            assertArrayEquals(data, FRAMED.decompress(Tools.run(data, "snzip", "-c")).value(), name);
        }
        final var data = Corpus.read("canterbury/alice29.txt");
        assertArrayEquals(data, Tools.run(chunked(1024).compress(data), "snzip", "-d", "-c"));
    }

    @Test
    @Tag("interop")
    void testTheRatioIsWithinFivePercentOfSnzip() {
        Tools.require("snzip");
        for (final var name : List.of("canterbury/alice29.txt", "large/world192.txt", "geo.protodata")) {
            final var data = Corpus.read(name);
            final var ours = FRAMED.compress(data).length;
            final var theirs = Tools.run(data, "snzip", "-c").length;
            assertTrue(ours <= theirs * 1.05, name + ": " + ours + " against snzip " + theirs);
        }
    }
}
