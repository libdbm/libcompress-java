package org.libdbm.compress.lz4;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.Limits;
import org.libdbm.compress.support.Aircompressor;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Tools;

/** High-compression levels 2-9: round trips, ratio by level, 64K boundaries, aircompressor and the {@code lz4} tool. */
class LZ4HighTests {

    private static LZ4Codec codec(final int level) {
        return new LZ4Codec(LZ4Options.defaults().withLevel(level));
    }

    private static void roundTrip(final LZ4Codec codec, final byte[] data, final String label) {
        final var compressed = codec.compress(data);
        assertArrayEquals(data, codec.decompress(compressed).value(), label);
        assertArrayEquals(data, codec.decompress(compressed, data.length).value(), label);
    }

    @Test
    void testEveryLevelRoundTripsInEveryFormat() {
        final var data = Corpus.read("html");
        for (var level = 1; level <= 9; level++) {
            for (final var format : LZ4Format.values()) {
                roundTrip(new LZ4Codec(LZ4Options.defaults().withLevel(level).withFormat(format)), data,
                        format + " level " + level);
            }
        }
    }

    @Test
    void testTheCorpusAndEdgeCasesRoundTripAtLevel9() {
        final var codec = codec(9);
        for (final var name : Corpus.names()) {
            if (!name.startsWith("large/")) {
                roundTrip(codec, Corpus.read(name), name);
            }
        }
        for (final var entry : Corpus.edges().entrySet()) {
            roundTrip(codec, entry.getValue(), entry.getKey());
        }
    }

    @Test
    void testLevel9IsNoLargerThanLevel1() {
        final var data = Corpus.read("canterbury/alice29.txt");
        assertTrue(codec(9).compress(data).length <= codec(1).compress(data).length);
    }

    @Test
    void testTheRatioImprovesMonotonicallyFromLevel1To9() {
        for (final var name : List.of("large/world192.txt", "geo.protodata")) {
            final var data = Corpus.read(name);
            final var sizes = new int[9];
            for (var level = 1; level <= 9; level++) {
                sizes[level - 1] = codec(level).compress(data).length;
            }
            for (var i = 1; i < sizes.length; i++) {
                assertTrue(sizes[i] <= sizes[i - 1], name + " level " + (i + 1) + ": " + Arrays.toString(sizes));
            }
            assertTrue(sizes[8] < sizes[0], name + " " + Arrays.toString(sizes));
        }
    }

    @Test
    void testHighCompressionReachesAMatchAtOffset65535() {
        for (var level = 2; level <= 9; level++) {
            final var raw = new LZ4Codec(LZ4Options.defaults().withLevel(level).withFormat(LZ4Format.RAW));
            final var near = raw.compress(spaced(65535));
            final var far = raw.compress(spaced(65536));
            assertTrue(near.length < far.length - 50, "level " + level);
            roundTrip(raw, spaced(65535), "level " + level);
        }
    }

    private static byte[] spaced(final int distance) {
        final var repeat = Corpus.random(64, 7);
        return ByteBuffer.allocate(distance + 128).put(repeat).put(Corpus.random(distance - 64, 11)).put(repeat)
                .put(Corpus.random(64, 13)).array();
    }

    @Test
    void testHighCompressionHandlesThe64KBlockBoundary() {
        final var data = new byte[65536];
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        roundTrip(new LZ4Codec(LZ4Options.defaults().withLevel(9).withBlock(64 * 1024)), data, "64K");
    }

    @Test
    void testAircompressorDecodesHighCompressionBlocks() {
        final var raw = new LZ4Codec(LZ4Options.defaults().withLevel(9).withFormat(LZ4Format.RAW));
        for (final var name : List.of("canterbury/alice29.txt", "kppkn.gtb", "geo.protodata", "large/E.coli")) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, Aircompressor.LZ4.decompress(raw.compress(data), data.length), name);
        }
    }

    @Test
    void testDecodingWithSizeAgreesWithDecodingWithoutItAtLevel9() {
        final var raw = new LZ4Codec(LZ4Options.defaults().withLevel(9).withFormat(LZ4Format.RAW));
        final var data = Corpus.read("canterbury/alice29.txt");
        final var block = raw.compress(data);
        final var random = new Random(9);
        for (var i = 0; i < 1500; i++) {
            final var mutant = block.clone();
            mutant[random.nextInt(mutant.length)] ^= (byte) (1 << random.nextInt(8));
            final var cut = random.nextInt(8) == 0 ? 1 + random.nextInt(mutant.length - 1) : mutant.length;
            final var input = Arrays.copyOf(mutant, cut);
            final var general = raw.decompress(input);
            final var exact = raw.decompress(input, data.length);
            if (general.ok() && general.value().length == data.length) {
                assertArrayEquals(general.value(), exact.value(), "mutant " + i);
            } else {
                assertFalse(exact.ok(), "mutant " + i);
            }
        }
    }

    @Test
    void testCorruptHighCompressionFramesNeverThrow() {
        final var codec = codec(9);
        Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.random(2000))));
    }

    @Test
    @Tag("interop")
    void testTheLz4ToolDecodesEveryLevel() {
        Tools.require("lz4");
        final var data = Corpus.read("canterbury/alice29.txt");
        for (var level = 2; level <= 9; level++) {
            assertArrayEquals(data, Tools.run(codec(level).compress(data), "lz4", "-d", "-c"), "level " + level);
        }
    }

    @Test
    @Tag("interop")
    void testLevel9IsWithinFivePercentOfTheLz4Tool() {
        Tools.require("lz4");
        for (final var name : List.of("large/world192.txt", "geo.protodata")) {
            final var data = Corpus.read(name);
            final var ours = codec(9).compress(data).length;
            final var theirs = Tools.run(data, "lz4", "-c", "-9").length;
            assertTrue(ours <= theirs * 1.05, name + ": " + ours + " against lz4 -9 " + theirs);
        }
    }
}
