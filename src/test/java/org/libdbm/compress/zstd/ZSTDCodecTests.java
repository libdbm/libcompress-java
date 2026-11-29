package org.libdbm.compress.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.Limits;
import org.libdbm.compress.support.Aircompressor;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Tools;

/** Zstd encoding: round trips, block and literal section types, compression ratios, and compatibility with tools. */
class ZSTDCodecTests {

    private static final ZSTDCodec CODEC = new ZSTDCodec();

    private static ZSTDCodec codec(final int level) {
        return new ZSTDCodec(ZSTDOptions.defaults().withLevel(level));
    }

    private static void roundTrip(final ZSTDCodec codec, final byte[] data, final String label) {
        final var frame = codec.compress(data);
        assertArrayEquals(data, CODEC.decompress(frame).value(), label);
        assertArrayEquals(data, CODEC.decompress(frame, data.length).value(), label);
    }

    /** 64KB of bytes from {@code [base, base + range)}, skewed towards {@code base}. */
    private static byte[] skewed(final int base, final int range) {
        final var random = new Random(7);
        final var data = new byte[64 * 1024];
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) (base + (int) (random.nextDouble() * random.nextDouble() * range));
        }
        return data;
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCases() {
        for (final var name : Corpus.names()) {
            roundTrip(CODEC, Corpus.read(name), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            roundTrip(CODEC, entry.getValue(), entry.getKey());
        }
    }

    @Test
    void testEveryLevelRoundTripsAndAircompressorDecodesIt() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (var level = 1; level <= 22; level++) {
            final var frame = codec(level).compress(data);
            assertArrayEquals(data, CODEC.decompress(frame).value(), "level " + level);
            assertArrayEquals(data, Aircompressor.ZSTD.decompress(frame, data.length), "level " + level);
        }
    }

    @Test
    void testNoLevelFallsBackToARawBlock() {
        final var names = List.of("canterbury/alice29.txt", "canterbury/kennedy.xls", "kppkn.gtb", "house.jpg",
                "geo.protodata", "html", "calgary/obj2");
        for (final var level : new int[] {1, 3, 6, 19}) {
            final var strict = new ZSTDCodec(ZSTDOptions.defaults().withLevel(level).withStrict(true));
            for (final var name : names) {
                roundTrip(strict, Corpus.read(name), name + " level " + level);
            }
        }
    }

    @Test
    void testHigherLevelsAreNotWorseThanLevel3() {
        final var data = Corpus.read("canterbury/kennedy.xls");
        final var base = codec(3).compress(data).length;
        for (final var level : new int[] {6, 9, 19}) {
            assertTrue(codec(level).compress(data).length <= base * 1.01, "level " + level);
        }
    }

    @Test
    void testValidationAcceptsEveryBlock() {
        final var validated = new ZSTDCodec(ZSTDOptions.defaults().withValidate(true));
        for (final var name : List.of("canterbury/alice29.txt", "house.jpg", "large/E.coli")) {
            final var data = Corpus.read(name);
            assertArrayEquals(CODEC.compress(data), validated.compress(data), name);
        }
    }

    @Test
    void testValidationAcceptsAFramePastTheWindow() {
        // Four copies of E.coli, 18.6MB: the validator's buffer fills at 16MB and slides its history to the 8MB
        // window, and matches reach 4.6MB back to the previous copy.
        final var coli = Corpus.read("large/E.coli");
        final var data = new byte[4 * coli.length];
        for (var i = 0; i < 4; i++) {
            System.arraycopy(coli, 0, data, i * coli.length, coli.length);
        }
        final var validated = new ZSTDCodec(ZSTDOptions.defaults().withValidate(true));
        assertArrayEquals(CODEC.compress(data), validated.compress(data));
    }

    @Test
    void testEveryBlockSizeRoundTrips() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var block : new int[] {1, 1000, 4096, 16 * 1024, 64 * 1024, 128 * 1024}) {
            roundTrip(new ZSTDCodec(ZSTDOptions.defaults().withBlock(block)), data, "block " + block);
        }
    }

    @Test
    void testBlockTypes() {
        final var random = Corpus.random(10_000);
        final var raw = CODEC.compress(random);
        // Magic (4), descriptor (1), a 2-byte content size, then the block header.
        assertEquals(0, (raw[7] >> 1) & 3, "raw block for incompressible data");
        final var zeros = CODEC.compress(new byte[1000]);
        assertEquals(1, (zeros[7] >> 1) & 3, "RLE block for one repeated byte");
        final var text = CODEC.compress(Corpus.read("canterbury/alice29.txt"));
        assertEquals(2, (text[9] >> 1) & 3, "compressed block for text");
    }

    /**
     * The literal section type (0 raw, 1 RLE, 2 Huffman, 3 Huffman with the previous tree) of each compressed block.
     */
    private static List<Integer> sections(final byte[] frame) {
        final var flags = frame[4] & 0xFF;
        final var single = (flags & 0x20) != 0;
        final var width = flags >>> 6;
        var at = 5 + (single ? 0 : 1) + (width == 0 ? (single ? 1 : 0) : 1 << width);
        final var types = new ArrayList<Integer>();
        while (true) {
            final var header = (frame[at] & 0xFF) | (frame[at + 1] & 0xFF) << 8 | (frame[at + 2] & 0xFF) << 16;
            at += 3;
            final var type = (header >>> 1) & 3;
            if (type == 2) {
                types.add(frame[at] & 3);
            }
            at += type == 1 ? 1 : header >>> 3;
            if ((header & 1) != 0) {
                return types;
            }
        }
    }

    @Test
    void testLiteralsOfOneByteAreAnRLESection() {
        // A random block, then blocks of random slices of it, each followed by 'z' and padded with 'z' at both ends,
        // so that every literal in those blocks is 'z'.
        final var random = new Random(7);
        final var source = new byte[4096];
        random.nextBytes(source);
        final var data = Arrays.copyOf(source, 64 * 1024);
        for (var start = 4096; start < data.length; start += 4096) {
            Arrays.fill(data, start, start + 4096, (byte) 'z');
            var at = start + 16;
            while (at < start + 4096 - 120) {
                final var length = 40 + random.nextInt(60);
                System.arraycopy(source, random.nextInt(source.length - length), data, at, length);
                at += length + 1;
            }
        }
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLevel(19).withBlock(4096));
        final var frame = codec.compress(data);
        assertTrue(sections(frame).contains(1), "sections " + sections(frame));
        assertArrayEquals(data, codec.decompress(frame).value());
        assertArrayEquals(data, Aircompressor.ZSTD.decompress(frame, data.length));
    }

    @Test
    void testSimilarBlocksReuseThePreviousHuffmanTree() {
        final var data = Corpus.read("large/world192.txt");
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withBlock(4096));
        final var frame = codec.compress(data);
        assertTrue(sections(frame).contains(3), "no block reused the previous tree");
        assertArrayEquals(data, codec.decompress(frame).value());
        assertArrayEquals(data, Aircompressor.ZSTD.decompress(frame, data.length));
    }

    @Test
    void testTheChecksumIsWrittenWhenAsked() {
        final var data = Corpus.read("canterbury/fields.c");
        final var with = new ZSTDCodec(ZSTDOptions.defaults().withChecksum(true)).compress(data);
        final var without = CODEC.compress(data);
        assertEquals(without.length + 4, with.length);
        assertArrayEquals(data, CODEC.decompress(with).value());
    }

    @Test
    void testContentAbove8MBUsesAWindowDescriptor() {
        final var data = new byte[(8 << 20) + 1000];
        final var text = Corpus.read("large/E.coli");
        for (var i = 0; i < data.length; i++) {
            data[i] = text[i % text.length];
        }
        final var frame = CODEC.compress(data);
        assertEquals(0, frame[4] & 0x20, "not a single segment");
        assertEquals(13 << 3, frame[5] & 0xFF, "an 8MB window");
        assertArrayEquals(data, CODEC.decompress(frame).value());
    }

    @Test
    void testHuffmanLiteralsAboveByte128Compress() {
        final var low = CODEC.compress(skewed(32, 64));
        final var high = skewed(160, 64);
        final var compressed = CODEC.compress(high);
        assertTrue(compressed.length <= low.length * 1.02, compressed.length + " against " + low.length);
        assertArrayEquals(high, CODEC.decompress(compressed).value());
        final var data = skewed(32, 64);
        data[100] = (byte) 200;
        assertTrue(CODEC.compress(data).length <= low.length * 1.02);
    }

    @Test
    void testAFullByteAlphabetUsesFSECompressedWeights() {
        final var data = skewed(0, 256);
        final var frame = new ZSTDCodec(ZSTDOptions.defaults().withStrict(true)).compress(data);
        // Frame: magic (4), descriptor (1), a 2-byte content size (64KB), block header (3), then the literals.
        final var literals = 4 + 1 + 2 + 3;
        assertEquals(2, frame[literals] & 3, "compressed literals");
        final var format = (frame[literals] >> 2) & 3;
        final var tree = frame[literals + (format < 2 ? 3 : format + 2)] & 0xFF;
        assertTrue(tree < 128, "FSE-compressed weights, header byte " + tree);
        assertArrayEquals(data, CODEC.decompress(frame).value());
    }

    @Test
    void testMeetsTheCompressionRatioFloorsOnTheCorpus() {
        final var floors = Map.of("canterbury/alice29.txt", 62.5, "calgary/paper1", 63.0, "large/bible.txt", 70.5,
                "canterbury/kennedy.xls", 88.5, "calgary/geo", 32.0);
        for (final var entry : floors.entrySet()) {
            final var data = Corpus.read(entry.getKey());
            final var savings = (data.length - CODEC.compress(data).length) * 100.0 / data.length;
            assertTrue(savings >= entry.getValue(), entry.getKey() + ": " + savings + "% below the floor");
        }
    }

    @Test
    void testTheLevel3CorpusTotalIsWithinOnePercentOfAircompressor() {
        var ours = 0L;
        var theirs = 0L;
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            ours += CODEC.compress(data).length;
            theirs += Aircompressor.ZSTD.compress(data).length;
        }
        assertTrue(ours <= theirs * 1.01, ours + " against aircompressor's " + theirs);
    }

    @Test
    void testABlockWithoutMatchesCompressesItsLiterals() {
        final var data = skewed(32, 64);
        final var frame = CODEC.compress(data);
        // Magic (4), descriptor (1), a 2-byte content size, then the block header.
        assertEquals(2, (frame[7] >> 1) & 3, "a compressed block");
        assertTrue(frame.length < data.length * 0.9, frame.length + " bytes");
        assertArrayEquals(data, Aircompressor.ZSTD.decompress(frame, data.length));
    }

    @Test
    void testOptionsRejectWhatTheCodecRejects() {
        final var defaults = ZSTDOptions.defaults();
        assertEquals(new ZSTDOptions(3, 128 * 1024, false, false, false, Limits.DEFAULT, Limits.BUFFER, false,
                ZSTDOptions.MAX_WINDOW), defaults);
        assertThrows(IllegalArgumentException.class, () -> defaults.withLevel(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLevel(23));
        assertThrows(IllegalArgumentException.class, () -> defaults.withBlock(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withBlock(128 * 1024 + 1));
        assertThrows(IllegalArgumentException.class, () -> defaults.withWindow(0));
    }

    @Test
    void testCorruptFramesNeverThrow() {
        Fuzz.check(CODEC, Limits.DEFAULT, Fuzz.samples(CODEC, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.read("house.jpg"), Corpus.random(3000), new byte[0], Arrays.copyOf(skewed(0, 256), 20_000))));
    }

    @Test
    @Tag("interop")
    void testTheZstdToolDecodesOurFrames() {
        Tools.require("zstd");
        for (final var level : new int[] {1, 3, 9, 19, 22}) {
            final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLevel(level).withChecksum(true));
            for (final var name : Corpus.names()) {
                if (level > 9 && name.startsWith("large/")) {
                    continue;
                }
                final var data = Corpus.read(name);
                assertArrayEquals(data, Tools.run(codec.compress(data), "zstd", "-d", "-c", "-q"),
                        name + " level " + level);
            }
        }
        for (final var data : List.of(skewed(0, 256), skewed(160, 64))) {
            assertArrayEquals(data, Tools.run(CODEC.compress(data), "zstd", "-d", "-c", "-q"));
        }
    }

    @Test
    @Tag("large")
    void testA200MBFrameRoundTripsAndAircompressorDecodesIt() {
        // Text and random runs alternate, so compressed and raw blocks both occur, in a frame far above the 8MB
        // single-segment limit with a 4-byte content size.
        final var data = new byte[200 << 20];
        final var text = Corpus.read("large/bible.txt");
        final var random = new Random(200);
        var at = 0;
        while (at < data.length) {
            final var size = Math.min(text.length, data.length - at);
            System.arraycopy(text, 0, data, at, size);
            at += size;
            final var noise = Math.min(1 << 20, data.length - at);
            final var chunk = new byte[noise];
            random.nextBytes(chunk);
            System.arraycopy(chunk, 0, data, at, noise);
            at += noise;
        }
        final var frame = CODEC.compress(data);
        assertTrue(frame.length < data.length / 2, "frame of " + frame.length + " bytes");
        assertArrayEquals(data, CODEC.decompress(frame, data.length).value());
        assertArrayEquals(data, Aircompressor.ZSTD.decompress(frame, data.length));
    }

    @Test
    void testChainsLeadAcrossTheWindowFromLevel4() {
        // world192.txt at level 9 was 626,146 bytes while chains led back only 64KB; with longer chains it is about
        // 579,000. Output is deterministic, so the bound tells the two apart.
        final var data = Corpus.read("large/world192.txt");
        final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLevel(9));
        final var compressed = codec.compress(data);
        assertTrue(compressed.length < 600_000, "level 9: " + compressed.length + " bytes");
        assertArrayEquals(data, codec.decompress(compressed).value());
    }
}
