package com.libdbm.compress.brotli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Pages;

/**
 * Brotli decoding: the reference fixtures written by the {@code brotli} 1.2.1 tool at qualities 0, 1, 5, 9 and 11
 * (and windows 10, 16 and 24 at qualities 1 and 9), short hand-written streams, field validation, limits, and
 * malformed input.
 */
class BrotliDecodeTests {

    private static final BrotliCodec CODEC = new BrotliCodec();

    /** The fixtures the {@code brotli} 1.2.1 tool wrote, relative to the fixture directory. */
    private static List<String> fixtures() throws IOException {
        final var root = Corpus.FIXTURES.resolve("brotli");
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(path -> path.toString().endsWith(".br")).map(path -> root.relativize(path).toString())
                    .sorted().toList();
        }
    }

    @Test
    void testDecodesEveryReferenceFixture() throws IOException {
        final var names = fixtures();
        assertEquals(66, names.size());
        for (final var name : names) {
            final var source = name.replaceFirst("\\.q\\d+(\\.w\\d+)?\\.br$", "");
            final var expected = Corpus.read(source);
            final var compressed = Corpus.fixture("brotli/" + name);
            assertArrayEquals(expected, CODEC.decompress(compressed).value(), name);
            assertArrayEquals(expected, CODEC.decompress(compressed, expected.length).value(), name);
        }
    }

    private static byte[] hex(final String value) {
        return HexFormat.of().parseHex(value);
    }

    // Each stream below was checked against brotli -d 1.2.1: the valid ones decode there and the invalid ones are
    // reported as corrupt input.

    @Test
    void testDecodesTheMinimalEmptyStream() {
        assertArrayEquals(new byte[0], CODEC.decompress(hex("06")).value());
    }

    @Test
    void testReadsEveryWindowSize() {
        for (final var stream : List.of("06", "8101", "a101", "3f")) {
            assertArrayEquals(new byte[0], CODEC.decompress(hex(stream)).value(), stream);
        }
    }

    @Test
    void testDecodesAStoredMetaBlock() {
        assertArrayEquals("hello".getBytes(), CODEC.decompress(hex("40001068656c6c6f03")).value());
    }

    @Test
    void testSkipsMetadataMetaBlocks() {
        assertArrayEquals(new byte[0], CODEC.decompress(hex("2c0161626303")).value(), "3 bytes");
        assertArrayEquals(new byte[0], CODEC.decompress(hex("0c03")).value(), "no bytes");
        assertArrayEquals(new byte[0], CODEC.decompress(hex("5a02616263")).value(), "as the last block");
        final var long1 = new byte[4 + 258];
        System.arraycopy(hex("cc800000"), 0, long1, 0, 4);
        long1[261] = 0x03;
        assertArrayEquals(new byte[0], CODEC.decompress(long1).value(), "two-byte MSKIPLEN");
    }

    @Test
    void testRejectsBytesAfterALastMetadataMetaBlock() {
        assertEquals(Kind.FORMAT, CODEC.decompress(hex("5a0261626300")).error().kind());
    }

    @Test
    void testRejectsInvalidFields() {
        assertEquals(Kind.UNSUPPORTED, CODEC.decompress(hex("9101")).error().kind(), "large-window header");
        final var cases = Map.of("reserved metadata bit", "1c03", "MSKIPLEN leading zero byte", "cc0000000003",
                "MLEN leading zero nibble", "4400000168656c6c6f03", "non-zero padding before stored bytes",
                "40003068656c6c6f03", "non-zero padding at the end", "fe", "trailing byte", "0600",
                "truncated stored bytes", "40001068656c", "no last meta-block", "00001078", "empty input", "");
        for (final var entry : cases.entrySet()) {
            assertEquals(Kind.FORMAT, CODEC.decompress(hex(entry.getValue())).error().kind(), entry.getKey());
        }
    }

    @Test
    void testOptionsDefaultsAndRanges() {
        assertEquals(new BrotliOptions(6, 22, Limits.DEFAULT, Limits.BUFFER), BrotliOptions.defaults());
        assertEquals(9, BrotliOptions.defaults().withLevel(9).level());
        assertEquals(16, BrotliOptions.defaults().withWindow(16).window());
        for (final var level : new int[] {0, 12}) {
            assertThrows(IllegalArgumentException.class, () -> BrotliOptions.defaults().withLevel(level));
        }
        for (final var window : new int[] {9, 25}) {
            assertThrows(IllegalArgumentException.class, () -> BrotliOptions.defaults().withWindow(window));
        }
        assertThrows(IllegalArgumentException.class, () -> BrotliOptions.defaults().withLimit(-1));
        assertEquals("BROTLI", CODEC.name());
    }

    @Test
    void testTheLimitCapsAStoredMetaBlock() {
        final var stream = hex("40001068656c6c6f03");
        assertEquals(Kind.LIMIT, new BrotliCodec(BrotliOptions.defaults().withLimit(4)).decompress(stream).error()
                .kind());
        assertArrayEquals("hello".getBytes(),
                new BrotliCodec(BrotliOptions.defaults().withLimit(5)).decompress(stream).value());
        assertEquals(Kind.LIMIT, CODEC.decompress(stream, 4).error().kind(), "more than the expected size");
        assertEquals(Kind.FORMAT, CODEC.decompress(stream, 6).error().kind(), "less than the expected size");
    }

    @Test
    void testAOneShotDecodeGrowsAcrossMetaBlocksUpToTheLimit() {
        // Far above the four-times-input first guess, and split into many meta-blocks, so the output grows several
        // times between meta-blocks.
        final var data = new byte[3 << 20];
        final var line = "the quick brown fox jumps over the lazy dog 0123456789\n".getBytes();
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) (line[i % line.length] + (i % 7919 == 0 ? 1 : 0));
        }
        final var stream = CODEC.compress(data);
        assertTrue(data.length > stream.length * 4L);
        assertArrayEquals(data, CODEC.decompress(stream).value());
        assertArrayEquals(data,
                new BrotliCodec(BrotliOptions.defaults().withLimit(data.length)).decompress(stream).value());
        final var capped = new BrotliCodec(BrotliOptions.defaults().withLimit(data.length - 1)).decompress(stream);
        assertEquals(Kind.LIMIT, capped.error().kind());
        assertEquals("Decompressed size exceeds the limit of " + (data.length - 1) + " bytes", capped.error().message());
    }

    @Test
    void testAnExpectedSizeAboveTheLimitIsCappedBeforeAllocating() {
        final var stream = Corpus.fixture("brotli/zeros.bin.q5.br");
        final var small = new BrotliCodec(BrotliOptions.defaults().withLimit(1000));
        assertEquals(Kind.LIMIT, small.decompress(stream, Integer.MAX_VALUE).error().kind());
    }

    @Test
    void testMutatedFixturesDecodeOrFailCleanly() throws IOException {
        final var random = new Random(11);
        final var codec = new BrotliCodec(BrotliOptions.defaults().withLimit(4 << 20));
        for (final var name : fixtures()) {
            final var data = Corpus.fixture("brotli/" + name);
            if (data.length < 2) {
                continue;
            }
            for (var i = 0; i < 20; i++) {
                final var mutant = data.clone();
                final var position = random.nextInt(data.length);
                if (random.nextBoolean()) {
                    mutant[position] ^= (byte) (1 << random.nextInt(8));
                } else {
                    mutant[position] = (byte) random.nextInt(256);
                }
                // Decoding returns a Result for any input; an exception here fails the test.
                assertNotNull(codec.decompress(mutant), name + " mutant " + i + " at " + position);
            }
        }
    }

    @Test
    void testRejectsTruncation() throws IOException {
        final var random = new Random(13);
        for (final var name : fixtures()) {
            final var data = Corpus.fixture("brotli/" + name);
            final var cuts = new int[data.length <= 512 ? data.length : 64];
            for (var i = 0; i < cuts.length; i++) {
                cuts[i] = data.length <= 512 ? i : random.nextInt(data.length);
            }
            for (final var cut : cuts) {
                assertEquals(Kind.FORMAT, CODEC.decompress(Arrays.copyOf(data, cut)).error().kind(),
                        name + " cut at " + cut);
            }
        }
    }

    @Test
    void testRandomNoiseDecodesOrFailsCleanly() {
        final var random = new Random(17);
        final var codec = new BrotliCodec(BrotliOptions.defaults().withLimit(1 << 20));
        for (var i = 0; i < 2000; i++) {
            final var noise = Corpus.random(random.nextInt(300) + 1, i + 1);
            // Decoding returns a Result for any input; an exception here fails the test.
            assertNotNull(codec.decompress(noise), "noise " + i);
        }
    }

    @Test
    void testCorruptReferenceStreamsNeverThrow() {
        // The tool's streams use block switching, context maps and the dictionary, which ours do not.
        final var samples = Stream.of("calgary/paper1.q11.br", "lorem.txt.q5.br", "random.bin.q11.br",
                "zeros.bin.q0.br").map(name -> new Fuzz.Sample(
                        Corpus.read(name.replaceFirst("\\.q\\d+(\\.w\\d+)?\\.br$", "")),
                        Corpus.fixture("brotli/" + name))).toList();
        Fuzz.check(CODEC, Limits.DEFAULT, samples);
    }

    @Test
    @Tag("large")
    void testParquetBrotliPagesDecode() {
        // Sizes and CRC-32s from the reference brotli 1.2.1 tool; two pages decode to just over 1 GB.
        final var expected = List.of(new long[] {1_073_741_828, 0x1A7E920CL}, new long[] {15, 0xEAF2B06FL},
                new long[] {1_073_741_840, 0xA47C13C4L}, new long[] {4, 0x99F8B879L}, new long[] {15, 0x63E14F6FL});
        final var pages = Pages.read(Corpus.fixture("parquet/large_string_map.brotli.parquet"));
        assertEquals(expected.size(), pages.size());
        final var codec = new BrotliCodec(BrotliOptions.defaults().withLimit(Integer.MAX_VALUE));
        for (var i = 0; i < pages.size(); i++) {
            final var page = pages.get(i);
            assertEquals(4, page.codec(), "page " + i + " is BROTLI");
            assertEquals(expected.get(i)[0], page.size(), "page " + i);
            final var result = codec.decompress(page.data(), page.size());
            assertTrue(result.ok(), () -> result.error().toString());
            final var crc = new CRC32();
            crc.update(result.value());
            assertEquals(expected.get(i)[1], crc.getValue(), "page " + i);
        }
    }
}
