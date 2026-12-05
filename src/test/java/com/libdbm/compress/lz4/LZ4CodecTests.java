package com.libdbm.compress.lz4;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.Kind;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Tools;

/** Frame encoding at level 1: round trips, block sizes, checksums, concatenated frames, and the {@code lz4} tool. */
class LZ4CodecTests {

    private static final LZ4Codec FRAME = new LZ4Codec();

    private static void roundTrip(final LZ4Codec codec, final byte[] data, final String label) {
        final var frame = codec.compress(data);
        assertArrayEquals(data, codec.decompress(frame).value(), label);
        assertArrayEquals(data, codec.decompress(frame, data.length).value(), label);
    }

    private static byte[] pattern(final int length, final int multiplier, final int add) {
        final var data = new byte[length];
        for (var i = 0; i < length; i++) {
            data[i] = (byte) ((i * multiplier + add) % 251);
        }
        return data;
    }

    @Test
    void testDecompressesTheStoredFixtures() {
        for (final var name : List.of("html", "zeros.bin", "random.bin", "empty.txt")) {
            assertArrayEquals(Corpus.read(name), FRAME.decompress(Corpus.fixture("lz4/" + name + ".lz4")).value(),
                    name);
        }
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCases() {
        for (final var name : Corpus.names()) {
            roundTrip(FRAME, Corpus.read(name), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            roundTrip(FRAME, entry.getValue(), entry.getKey());
        }
    }

    @Test
    void testHighlyCompressibleDataShrinksSubstantially() {
        final var data = new byte[100_000];
        assertTrue(FRAME.compress(data).length < data.length / 2);
    }

    @Test
    void testEveryBlockSizeRoundTrips() {
        final var data = Corpus.read("large/E.coli");
        for (final var block : new int[] {64 * 1024, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024, 1000, 100_000}) {
            roundTrip(new LZ4Codec(LZ4Options.defaults().withBlock(block)), data, "block " + block);
        }
    }

    @Test
    void testDataAtAndAcrossTheBlockBoundary() {
        final var codec = new LZ4Codec(LZ4Options.defaults().withBlock(64 * 1024));
        roundTrip(codec, pattern(64 * 1024, 7, 0), "exactly one block");
        roundTrip(codec, pattern(64 * 1024 * 3 + 17, 7, 0), "several blocks");
    }

    @Test
    void testTheContentChecksumIsOptional() {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var with = FRAME.compress(data);
        final var without = new LZ4Codec(LZ4Options.defaults().withChecksum(false)).compress(data);
        assertEquals(with.length, without.length + 4);
        assertEquals(0x6C, with[4]);
        assertEquals(0x68, without[4]);
        roundTrip(new LZ4Codec(LZ4Options.defaults().withChecksum(false)), data, "without a checksum");
    }

    @Test
    void testIncompressibleBlocksAreStored() {
        final var data = Corpus.random(1000);
        final var frame = FRAME.compress(data);
        // The first block field follows the 15-byte header, which declares the content size.
        final var field = ByteBuffer.wrap(frame, 15, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        assertEquals(data.length | 0x80000000, field);
    }

    @Test
    void testTwoAppendedFramesDecodeToTheConcatenation() {
        final var a = pattern(3000, 7, 0);
        final var b = pattern(2000, 13, 5);
        final var joined = join(FRAME.compress(a), FRAME.compress(b));
        assertArrayEquals(join(a, b), FRAME.decompress(joined).value());
    }

    @Test
    void testTheLimitIsCumulativeAcrossFrames() {
        final var joined = join(FRAME.compress(pattern(3000, 7, 0)), FRAME.compress(pattern(2000, 13, 5)));
        assertEquals(Kind.LIMIT, new LZ4Codec(LZ4Options.defaults().withLimit(4000)).decompress(joined).error()
                .kind());
        final var exact = join(FRAME.compress(Corpus.random(100, 1)), FRAME.compress(Corpus.random(900, 2)));
        assertEquals(Kind.LIMIT, new LZ4Codec(LZ4Options.defaults().withLimit(100)).decompress(exact).error().kind());
    }

    @Test
    void testMeetsTheCompressionRatioFloorsOnTheCorpus() {
        final var floors = Map.of("canterbury/alice29.txt", 39.0, "calgary/paper1", 43.0, "large/bible.txt", 46.0);
        for (final var entry : floors.entrySet()) {
            final var data = Corpus.read(entry.getKey());
            final var savings = (data.length - FRAME.compress(data).length) * 100.0 / data.length;
            assertTrue(savings >= entry.getValue(), entry.getKey() + ": " + savings + "% below the floor");
        }
    }

    @Test
    @Tag("interop")
    void testTheLz4ToolDecodesOurFrames() {
        Tools.require("lz4");
        for (final var options : List.of(LZ4Options.defaults(), LZ4Options.defaults().withBlock(64 * 1024),
                LZ4Options.defaults().withChecksum(false), LZ4Options.defaults().withBlock(256 * 1024))) {
            final var codec = new LZ4Codec(options);
            for (final var name : List.of("large/E.coli", "canterbury/alice29.txt", "empty.txt", "random.bin",
                    "zeros.bin", "kppkn.gtb")) {
                final var data = Corpus.read(name);
                assertArrayEquals(data, Tools.run(codec.compress(data), "lz4", "-d", "-c"), name + " " + options);
            }
        }
    }

    @Test
    @Tag("interop")
    void testFramesRoundTripBetweenTheLibraryAndTheTool() {
        Tools.require("lz4");
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, FRAME.decompress(Tools.run(data, "lz4", "-c")).value(), name);
            assertArrayEquals(data, Tools.run(FRAME.compress(data), "lz4", "-d", "-c"), name);
        }
    }

    private static byte[] join(final byte[] first, final byte[] second) {
        return ByteBuffer.allocate(first.length + second.length).put(first).put(second).array();
    }
}
