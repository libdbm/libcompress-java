package com.libdbm.compress.lz4;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.support.Aircompressor;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Pages;

/** Raw LZ4 blocks: round trips, Parquet LZ4_RAW pages, offsets, capacity and bound, and aircompressor agreement. */
class LZ4RawTests {

    private static final LZ4Codec RAW = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW));

    private static Map<String, byte[]> cases() {
        final var cases = new LinkedHashMap<String, byte[]>();
        cases.put("empty", new byte[0]);
        cases.put("tiny", new byte[] {1, 2, 3});
        cases.put("text", "the quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.US_ASCII));
        final var values = new byte[256];
        for (var i = 0; i < 256; i++) {
            values[i] = (byte) i;
        }
        cases.put("all byte values", values);
        cases.put("incompressible 4k", Corpus.random(4096));
        final var quick = "the quick ".getBytes(StandardCharsets.US_ASCII);
        final var repetitive = new byte[1 << 20];
        for (var i = 0; i < repetitive.length; i++) {
            repetitive[i] = quick[i % quick.length];
        }
        cases.put("repetitive 1M", repetitive);
        cases.put("incompressible 2M", Corpus.random(2 << 20, 0xABCDEF));
        return cases;
    }

    @Test
    void testRoundTripsTheRawCases() {
        for (final var entry : cases().entrySet()) {
            final var block = RAW.compress(entry.getValue());
            assertArrayEquals(entry.getValue(), RAW.decompress(block).value(), entry.getKey());
            assertArrayEquals(entry.getValue(), RAW.decompress(block, entry.getValue().length).value(), entry.getKey());
        }
    }

    @Test
    void testDecodesALongOverlappingMatchThatEndsNearTheEndOfAnExactBuffer() {
        // One long match at each short distance, ending 5 bytes before the end (the format's last literals), so
        // into a buffer of the exact size it runs into the last 8 bytes, where no 8-byte store may pass the end.
        final var random = new Random(7);
        for (var distance = 1; distance <= 16; distance++) {
            for (final var length : new int[] {20, 21, 23, 100, 10_000}) {
                final var data = new byte[length];
                for (var i = 0; i < length; i++) {
                    data[i] = i < distance ? (byte) random.nextInt() : data[i - distance];
                }
                assertArrayEquals(data, RAW.decompress(RAW.compress(data), length).value(),
                        "distance " + distance + ", length " + length);
            }
        }
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCases() {
        for (final var name : Corpus.names()) {
            final var original = Corpus.read(name);
            assertArrayEquals(original, RAW.decompress(RAW.compress(original), original.length).value(), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            assertArrayEquals(entry.getValue(), RAW.decompress(RAW.compress(entry.getValue())).value(),
                    entry.getKey());
        }
    }

    @Test
    void testEmitsABareBlockNotAFrame() {
        final var block = RAW.compress("hello world".getBytes(StandardCharsets.US_ASCII));
        assertTrue(block.length >= 4);
        assertFalse(block[0] == 0x04 && block[1] == 0x22 && block[2] == 0x4D && block[3] == 0x18);
    }

    @Test
    void testCompressesRepetitiveDataWell() {
        final var data = new byte[10_000];
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) (i % 2 == 0 ? 'a' : 'b');
        }
        assertTrue(RAW.compress(data).length < data.length);
    }

    @Test
    void testEnforcesTheLimit() {
        final var data = new byte[10_000];
        Arrays.fill(data, (byte) 'a');
        final var block = RAW.compress(data);
        final var limited = new LZ4Codec(RAW.options().withLimit(16));
        final var error = limited.decompress(block).error();
        assertEquals(new ErrorDetails(Kind.LIMIT, "Decompressed size exceeds the limit of 16 bytes"), error);
    }

    @Test
    void testEmptyDataEncodesToOneTokenAndAnEmptyBlockIsRejected() {
        final var block = RAW.compress(new byte[0]);
        assertArrayEquals(new byte[] {0}, block);
        assertEquals(0, RAW.decompress(block).value().length);
        assertEquals(new ErrorDetails(Kind.FORMAT, "Empty LZ4 block"), RAW.decompress(new byte[0]).error());
    }

    @Test
    void testDecodingWithSizeAgreesWithDecodingWithoutIt() {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var block = RAW.compress(data);
        final var random = new Random(1);
        for (var i = 0; i < 1500; i++) {
            final var mutant = block.clone();
            mutant[random.nextInt(mutant.length)] ^= (byte) (1 << random.nextInt(8));
            final var cut = random.nextInt(8) == 0 ? 1 + random.nextInt(mutant.length - 1) : mutant.length;
            final var input = Arrays.copyOf(mutant, cut);
            final var general = RAW.decompress(input);
            final var exact = RAW.decompress(input, data.length);
            if (general.ok() && general.value().length == data.length) {
                assertArrayEquals(general.value(), exact.value(), "mutant " + i);
            } else {
                assertFalse(exact.ok(), "mutant " + i);
            }
        }
    }

    @Test
    void testOptionsRejectWhatTheCodecRejects() {
        final var defaults = LZ4Options.defaults();
        assertThrows(IllegalArgumentException.class, () -> defaults.withLevel(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLevel(10));
        assertThrows(IllegalArgumentException.class, () -> defaults.withBlock(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withBlock(LZ4Options.MAX_BLOCK + 1));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLimit(-1));
        assertThrows(IllegalArgumentException.class, () -> defaults.withBuffer(0));
        assertThrows(NullPointerException.class, () -> defaults.withFormat(null));
    }

    @Test
    void testTheDefaults() {
        assertEquals(new LZ4Options(LZ4Format.FRAME, 1, 4 << 20, true, Limits.DEFAULT, Limits.BUFFER, false),
                LZ4Options.defaults());
    }

    @Test
    void testRawIsABlockFormat() {
        assertThrows(UnsupportedOperationException.class, () -> RAW.input(null));
        assertThrows(UnsupportedOperationException.class, () -> RAW.output(null));
    }

    @Test
    void testParquetRawPagesDecode() {
        final var files = Map.of(
                "lz4_raw_compressed", List.of(new long[] {32, 0x0F572674L}, new long[] {28, 0xBE669E80L},
                        new long[] {38, 0x932C5B96L}),
                "lz4_raw_compressed_larger", List.<long[]>of(new long[] {400_000, 0x1A4A4A70L}),
                // Old parquet-cpp wrote the LZ4 codec as bare blocks.
                "non_hadoop_lz4_compressed", List.of(new long[] {16, 0x548961AEL}, new long[] {9, 0x636A6553L},
                        new long[] {14, 0x7D631FC6L}, new long[] {9, 0x8A09C066L}, new long[] {24, 0x8BCE8185L},
                        new long[] {10, 0x9F92CBE7L}));
        for (final var entry : files.entrySet()) {
            final var pages = Pages.read(Corpus.fixture("parquet/" + entry.getKey() + ".parquet"));
            assertEquals(entry.getValue().size(), pages.size(), entry.getKey());
            for (var i = 0; i < pages.size(); i++) {
                final var page = pages.get(i);
                final var bytes = RAW.decompress(page.data(), page.size()).value();
                final var crc = new CRC32();
                crc.update(bytes);
                assertEquals(entry.getValue().get(i)[0], page.size(), entry.getKey() + " page " + i);
                assertEquals(entry.getValue().get(i)[1], crc.getValue(), entry.getKey() + " page " + i);
            }
        }
    }

    @Test
    void testAircompressorDecodesOurBlocksAndWeDecodeItsBlocks() {
        for (final var name : Corpus.names()) {
            final var original = Corpus.read(name);
            if (original.length == 0) {
                continue;
            }
            assertArrayEquals(original, Aircompressor.LZ4.decompress(RAW.compress(original), original.length), name);
            assertArrayEquals(original, RAW.decompress(Aircompressor.LZ4.compress(original), original.length).value(),
                    name);
        }
    }

    @Test
    void testLevel1IsWithinOnePercentOfAircompressorOnEveryInput() {
        for (final var name : Corpus.names()) {
            final var original = Corpus.read(name);
            final var ours = RAW.compress(original).length;
            final var theirs = Aircompressor.LZ4.compress(original).length;
            assertTrue(ours <= theirs * 1.01, name + ": " + ours + " against " + theirs);
        }
    }

    @Test
    void testShortOverlappingOffsetsDecode() {
        final var random = new Random(7);
        for (var period = 1; period <= 12; period++) {
            for (final var length : new int[] {5, 8, 13, 31, 64, 1000}) {
                final var original = new byte[length + period];
                for (var i = 0; i < period; i++) {
                    original[i] = (byte) random.nextInt();
                }
                for (var i = period; i < original.length; i++) {
                    original[i] = original[i - period];
                }
                for (final var block : List.of(RAW.compress(original), Aircompressor.LZ4.compress(original))) {
                    assertArrayEquals(original, RAW.decompress(block, original.length).value(),
                            "period " + period + " length " + length);
                }
            }
        }
    }

    @Test
    void testAnOffsetBeyondTheOutputIsAFormatError() {
        // One literal 'a', then a match whose offset reaches one byte before the start of the output.
        assertEquals(new ErrorDetails(Kind.FORMAT, "Invalid match offset: 2 exceeds output length 1"),
                RAW.decompress(new byte[] {0x10, 'a', 2, 0}).error());
        assertEquals(Kind.FORMAT, RAW.decompress(new byte[] {0x10, 'a', 0, 0}).error().kind());
    }

    @Test
    void testTheDecoderNeverWritesBeyondTheCapacity() {
        final var original = Corpus.read("canterbury/alice29.txt");
        final var block = RAW.compress(original);
        final var decompressor = RAW.decompressor();
        for (final var capacity : new int[] {10, 1000, original.length - 1, original.length}) {
            final var output = new byte[capacity + 64];
            Arrays.fill(output, (byte) 0x5A);
            decompressor.decompress(block, 0, block.length, output, 32, capacity);
            for (var i = 0; i < 32; i++) {
                assertEquals(0x5A, output[i], "capacity " + capacity);
                assertEquals(0x5A, output[32 + capacity + i], "capacity " + capacity);
            }
        }
    }

    @Test
    void testTheCompressorNeverWritesBeyondTheBound() {
        final var original = Corpus.read("canterbury/alice29.txt");
        final var bound = RAW.bound(original.length);
        final var output = new byte[bound + 64];
        Arrays.fill(output, (byte) 0x5A);
        RAW.compressor().compress(original, 0, original.length, output, 32);
        for (var i = 0; i < 32; i++) {
            assertEquals(0x5A, output[i]);
            assertEquals(0x5A, output[32 + bound + i]);
        }
    }

    @Test
    void testAnOffsetIntoTheInputEncodesLikeACopy() {
        final var original = Corpus.read("canterbury/alice29.txt");
        final var copy = Arrays.copyOfRange(original, 1000, 60_000);
        final var output = new byte[RAW.bound(59_000)];
        final var count = RAW.compressor().compress(original, 1000, 59_000, output, 0);
        assertArrayEquals(RAW.compress(copy), Arrays.copyOf(output, count));
    }

    @Test
    void testAReusedCompressorGivesTheSameOutput() {
        final var large = Corpus.read("large/E.coli");
        final var small = Corpus.read("canterbury/fields.c");
        final var compressor = RAW.compressor();
        final var first = new byte[RAW.bound(large.length)];
        final var once = compressor.compress(small, 0, small.length, first, 0);
        compressor.compress(large, 0, large.length, new byte[RAW.bound(large.length)], 0);
        final var again = new byte[RAW.bound(small.length)];
        final var twice = compressor.compress(small, 0, small.length, again, 0);
        assertArrayEquals(Arrays.copyOf(first, once), Arrays.copyOf(again, twice));
    }

    @Test
    void testBoundRejectsOverflowingLength() {
        assertThrows(IllegalArgumentException.class, () -> RAW.bound(Integer.MAX_VALUE));
    }

    @Test
    void testCorruptBlocksNeverThrow() {
        final var inputs = List.of(Corpus.read("canterbury/alice29.txt"), Corpus.read("kppkn.gtb"),
                Arrays.copyOf(Corpus.read("house.jpg"), 20_000), new byte[5000], Corpus.random(3000));
        Fuzz.check(RAW, Limits.DEFAULT, Fuzz.samples(RAW, inputs));
    }
}
