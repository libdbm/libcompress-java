package com.libdbm.compress.deflate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.CompressionException;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Streaming;
import com.libdbm.compress.support.Tools;

/**
 * GZIP block compression: round trips, the header, concatenated members, limits, framing errors, corrupt input, and
 * compatibility with the JDK and the {@code gzip} tool.
 */
class GZIPCodecTests {

    private static final GZIPCodec CODEC = new GZIPCodec();

    private static GZIPCodec codec(final int level) {
        return new GZIPCodec(GZIPOptions.defaults().withLevel(level));
    }

    private static byte[] jdk(final byte[] member) {
        try (var input = new GZIPInputStream(new ByteArrayInputStream(member))) {
            return input.readAllBytes();
        } catch (final IOException error) {
            throw new AssertionError("the JDK rejected the member", error);
        }
    }

    private static byte[] join(final byte[]... parts) {
        final var output = new ByteArrayOutputStream();
        for (final var part : parts) {
            output.writeBytes(part);
        }
        return output.toByteArray();
    }

    @Test
    void testDecompressesTheStoredFixtures() {
        for (final var name : List.of("html", "zeros.bin", "random.bin", "empty.txt")) {
            assertArrayEquals(Corpus.read(name), CODEC.decompress(Corpus.fixture("gzip/" + name + ".gz")).value(),
                    name);
        }
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCasesAndTheJDKReadsThem() {
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            final var member = CODEC.compress(data);
            assertArrayEquals(data, CODEC.decompress(member).value(), name);
            assertArrayEquals(data, CODEC.decompress(member, data.length).value(), name);
            assertArrayEquals(data, jdk(member), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            assertArrayEquals(entry.getValue(), CODEC.decompress(CODEC.compress(entry.getValue())).value(),
                    entry.getKey());
        }
    }

    @Test
    void testDecodesJDKMembers() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var buffer = new ByteArrayOutputStream();
        try (var output = new GZIPOutputStream(buffer)) {
            output.write(data);
        }
        assertArrayEquals(data, CODEC.decompress(buffer.toByteArray()).value());
    }

    @Test
    void testEveryLevelRoundTripsAndHigherLevelsCompressBetter() {
        final var data = Corpus.read("canterbury/alice29.txt");
        var previous = Integer.MAX_VALUE;
        for (var level = 1; level <= 9; level++) {
            final var member = codec(level).compress(data);
            assertArrayEquals(data, CODEC.decompress(member).value(), "level " + level);
            if (level >= 6) {
                assertTrue(member.length <= previous, "level " + level);
            }
            previous = member.length;
        }
    }

    @Test
    void testMatchesReachBackAcross64KBlockBoundaries() {
        final var noise = Corpus.random(20_000, 5);
        final var data = join(noise, noise, noise, noise, noise);
        for (final var level : new int[] {1, 6, 9}) {
            assertTrue(codec(level).compress(data).length < 24_000, "level " + level);
        }
    }

    @Test
    void testShortInputUsesFixedHuffmanAsGzipDoes() {
        final var member = CODEC.compress("abc".getBytes(StandardCharsets.US_ASCII));
        assertEquals(23, member.length);
        assertArrayEquals("abc".getBytes(StandardCharsets.US_ASCII), CODEC.decompress(member).value());
    }

    @Test
    void testTheHeaderCarriesTheMetadata() {
        final var named = new GZIPCodec(GZIPOptions.defaults().withFilename("test.txt").withComment("Ünïcödé ✓"));
        final var member = named.compress("hello".getBytes());
        assertEquals(0x08 | 0x10, member[3]);
        final var text = new String(member, 10, member.length - 10, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("test.txt\0Ünïcödé ✓\0"), text);
        assertArrayEquals("hello".getBytes(), named.decompress(member).value());
        assertArrayEquals("hello".getBytes(), jdk(member));
        final var empty = new GZIPCodec(GZIPOptions.defaults().withFilename(""));
        assertArrayEquals("x".getBytes(), empty.decompress(empty.compress("x".getBytes())).value());
    }

    @Test
    void testTheDefaultHeaderIsDeterministic() {
        final var member = CODEC.compress("same".getBytes());
        assertArrayEquals(new byte[] {0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, 3}, Arrays.copyOf(member, 10));
        assertEquals(4, codec(1).compress(new byte[0])[8]);
        assertEquals(2, codec(9).compress(new byte[0])[8]);
        final var dated = new GZIPCodec(GZIPOptions.defaults().withMtime(0x12345678L));
        assertArrayEquals(new byte[] {0x78, 0x56, 0x34, 0x12}, Arrays.copyOfRange(dated.compress(new byte[0]), 4, 8));
    }

    @Test
    void testConcatenatedMembersDecodeToTheConcatenation() {
        final var first = Corpus.read("canterbury/fields.c");
        final var second = Corpus.read("canterbury/grammar.lsp");
        final var third = "third".getBytes();
        assertArrayEquals(join(first, second, third), CODEC.decompress(join(CODEC.compress(first),
                CODEC.compress(second), CODEC.compress(third))).value());
    }

    @Test
    void testTheLimitIsCumulativeAcrossMembers() {
        final var member = CODEC.compress(new byte[3000]);
        final var limited = new GZIPCodec(GZIPOptions.defaults().withLimit(5000));
        assertEquals(new ErrorDetails(Kind.LIMIT, "Decompressed size exceeds the limit of 5000 bytes"),
                limited.decompress(join(member, member)).error());
        assertEquals(3000, limited.decompress(member).value().length);
    }

    @Test
    void testTheLimitHoldsForLiteralsAtTheEndOfTheInput() {
        final var data = Corpus.random(1000, 4);
        final var member = CODEC.compress(data);
        for (final var size : new int[] {1, 500, 999}) {
            assertEquals(Kind.LIMIT, new GZIPCodec(GZIPOptions.defaults().withLimit(size)).decompress(member).error()
                    .kind(), "limit " + size);
        }
        assertArrayEquals(data, new GZIPCodec(GZIPOptions.defaults().withLimit(1000)).decompress(member).value());
    }

    @Test
    void testFramingErrorsAreFormatErrors() {
        final var member = CODEC.compress(Corpus.read("canterbury/fields.c"));
        final var cases = Map.of(
                "empty", new byte[0],
                "too short", new byte[] {0x1F, (byte) 0x8B, 8, 0, 0},
                "bad magic", join(new byte[] {0x1F, 0x00}, Arrays.copyOfRange(member, 2, member.length)),
                "bad method", corrupt(member, 2, 7),
                "reserved flags", corrupt(member, 3, 0x20),
                "truncated trailer", Arrays.copyOf(member, member.length - 3),
                "bad CRC", corrupt(member, member.length - 8, member[member.length - 8] ^ 1),
                "bad size", corrupt(member, member.length - 4, member[member.length - 4] ^ 1),
                "trailing garbage", join(member, new byte[] {1, 2, 3}));
        for (final var entry : cases.entrySet()) {
            final var result = CODEC.decompress(entry.getValue());
            assertEquals(Kind.FORMAT, result.ok() ? null : result.error().kind(), entry.getKey());
        }
    }

    private static byte[] corrupt(final byte[] data, final int at, final int value) {
        final var copy = data.clone();
        copy[at] = (byte) value;
        return copy;
    }

    @Test
    void testOptionalHeaderFieldsParse() throws IOException {
        final var deflate = new DeflateCodec().compress("fields".getBytes());
        final var crc = new CRC32();
        crc.update("fields".getBytes());
        final var trailer = new byte[8];
        for (var i = 0; i < 4; i++) {
            trailer[i] = (byte) (crc.getValue() >>> (8 * i));
            trailer[4 + i] = (byte) (6 >>> (8 * i));
        }
        final var header = new byte[] {0x1F, (byte) 0x8B, 8, 0x04 | 0x08 | 0x02, 0, 0, 0, 0, 0, 3, 3, 0, 'a', 'b',
            'c', 'n', 0};
        final var headerCrc = new CRC32();
        headerCrc.update(header);
        final var check = new byte[] {(byte) headerCrc.getValue(), (byte) (headerCrc.getValue() >>> 8)};
        assertArrayEquals("fields".getBytes(), CODEC.decompress(join(header, check, deflate, trailer)).value());
        assertArrayEquals("fields".getBytes(), Streaming.decompress(CODEC, join(header, check, deflate, trailer), 1));
        check[0] ^= 1;
        assertEquals(Kind.FORMAT, CODEC.decompress(join(header, check, deflate, trailer)).error().kind());
        final var corrupt = join(header, check, deflate, trailer);
        assertEquals(Kind.FORMAT, assertThrows(CompressionException.class,
                () -> Streaming.decompress(CODEC, corrupt, 1)).details().kind());
    }

    @Test
    void testOptionsRejectWhatTheCodecRejects() {
        final var defaults = GZIPOptions.defaults();
        assertEquals(new GZIPOptions(6, null, null, 0, Limits.DEFAULT, Limits.BUFFER, false), defaults);
        assertThrows(IllegalArgumentException.class, () -> defaults.withFilename("a\0b"));
        assertThrows(IllegalArgumentException.class, () -> defaults.withComment("\0"));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLevel(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLevel(10));
        assertThrows(IllegalArgumentException.class, () -> defaults.withMtime(-1));
        assertThrows(IllegalArgumentException.class, () -> defaults.withMtime(1L << 32));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLimit(-1));
        assertFalse(defaults.verified());
    }

    @Test
    void testMeetsTheCompressionRatioFloorsOnTheCorpus() {
        for (final var entry : Map.of("canterbury/alice29.txt", 58.0, "calgary/paper1", 61.0, "large/bible.txt",
                65.0).entrySet()) {
            final var data = Corpus.read(entry.getKey());
            final var savings = (data.length - CODEC.compress(data).length) * 100.0 / data.length;
            assertTrue(savings >= entry.getValue(), entry.getKey() + ": " + savings + "% below the floor");
        }
    }

    @Test
    void testCorruptMembersNeverThrow() {
        Fuzz.check(CODEC, Limits.DEFAULT, Fuzz.samples(CODEC, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(3000), new byte[0], new byte[50_000])));
    }

    @Test
    @Tag("interop")
    void testMembersRoundTripBetweenTheLibraryAndGzip() {
        Tools.require("gzip");
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, Tools.run(CODEC.compress(data), "gzip", "-d", "-c"), name);
            assertArrayEquals(data, CODEC.decompress(Tools.run(data, "gzip", "-c")).value(), name);
        }
        for (var level = 1; level <= 9; level++) {
            final var data = Corpus.read("canterbury/alice29.txt");
            assertArrayEquals(data, Tools.run(codec(level).compress(data), "gzip", "-d", "-c"), "level " + level);
            assertArrayEquals(data, CODEC.decompress(Tools.run(data, "gzip", "-c", "-" + level)).value(),
                    "gzip -" + level);
        }
    }
}
