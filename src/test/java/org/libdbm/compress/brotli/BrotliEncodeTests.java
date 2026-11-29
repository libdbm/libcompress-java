package org.libdbm.compress.brotli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.Limits;
import org.libdbm.compress.deflate.GZIPCodec;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Tools;

/**
 * Brotli encoding: output against recorded bytes, round trips over levels, windows and meta-block boundaries,
 * compression ratios, compressor reuse, and decoding of the output by the {@code brotli} tool.
 */
class BrotliEncodeTests {

    private static final BrotliCodec CODEC = new BrotliCodec();

    /** The windows each level is tried with: the smallest, the default and the largest. */
    private static final int[] WINDOWS = {10, 22, 24};

    private static BrotliCodec codec(final int level, final int window) {
        return new BrotliCodec(BrotliOptions.defaults().withLevel(level).withWindow(window));
    }

    private static void roundTrip(final BrotliCodec codec, final byte[] data, final String label) {
        final var compressed = codec.compress(data);
        assertTrue(compressed.length <= codec.bound(data.length), label + " is within the bound");
        assertArrayEquals(data, CODEC.decompress(compressed).value(), label);
        assertArrayEquals(data, CODEC.decompress(compressed, data.length).value(), label);
    }

    @Test
    void testOutputEqualsTheRecordedOutput() throws IOException {
        final var lines = Files.readAllLines(Corpus.FIXTURES.resolve("brotli/encoder.txt"), StandardCharsets.UTF_8);
        var count = 0;
        for (final var line : lines) {
            if (line.startsWith("#")) {
                continue;
            }
            final var fields = line.split(" ");
            final var level = Integer.parseInt(fields[1]);
            final var window = Integer.parseInt(fields[2]);
            final var compressed = codec(level, window).compress(Corpus.read(fields[0]));
            final var crc = new CRC32();
            crc.update(compressed);
            assertEquals(Integer.parseInt(fields[3]), compressed.length, line);
            assertEquals(Long.parseLong(fields[4].substring(2), 16), crc.getValue(), line);
            count++;
        }
        assertEquals(170, count);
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
    void testEveryLevelAndWindowRoundTrips() {
        final var inputs = Corpus.edges();
        inputs.put("alice29", Corpus.read("canterbury/alice29.txt"));
        inputs.put("geo", Corpus.read("geo.protodata"));
        for (var level = 1; level <= 11; level++) {
            for (final var window : WINDOWS) {
                final var codec = codec(level, window);
                for (final var entry : inputs.entrySet()) {
                    roundTrip(codec, entry.getValue(), entry.getKey() + " level " + level + " window " + window);
                }
            }
        }
    }

    @Test
    void testMetaBlockBoundariesRoundTrip() {
        // Meta-blocks are 256KB: sizes around one and two of them, of text and of random bytes.
        final var text = Corpus.read("calgary/book1");
        final var random = Corpus.random(600_000);
        for (final var size : new int[] {(1 << 18) - 1, 1 << 18, (1 << 18) + 1, (1 << 19) + 3}) {
            roundTrip(CODEC, Arrays.copyOf(text, size), "text of " + size);
            roundTrip(CODEC, Arrays.copyOf(random, size), "random of " + size);
        }
    }

    @Test
    void testShortInputsRoundTrip() {
        for (var size = 0; size <= 12; size++) {
            final var data = new byte[size];
            for (var i = 0; i < size; i++) {
                data[i] = (byte) (i % 3);
            }
            for (final var level : new int[] {1, 4, 11}) {
                roundTrip(codec(level, 22), data, size + " bytes at level " + level);
            }
        }
    }

    @Test
    void testIncompressibleInputIsStored() {
        // A stored meta-block costs a few bytes of header, so random input grows by little more than that.
        final var data = Corpus.random(100_000);
        final var compressed = CODEC.compress(data);
        assertTrue(compressed.length <= data.length + 8, compressed.length + " bytes");
    }

    @Test
    void testRepetitiveInputCompressesWell() {
        final var compressed = CODEC.compress(new byte[1 << 20]);
        assertTrue(compressed.length < 100, compressed.length + " bytes");
    }

    @Test
    void testHigherLevelsAreNotWorseOnText() {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var low = codec(1, 22).compress(data).length;
        final var middle = codec(6, 22).compress(data).length;
        final var high = codec(11, 22).compress(data).length;
        assertTrue(high <= middle && middle <= low, low + " " + middle + " " + high);
    }

    @Test
    void testBeatsGZIPLevel6OnText() {
        // Brotli at level 5 against GZIP at its default level 6.
        final var gzip = new GZIPCodec();
        for (final var name : new String[] {"canterbury/alice29.txt", "html", "calgary/book1"}) {
            final var data = Corpus.read(name);
            final var deflated = gzip.compress(data).length;
            final var compressed = codec(5, 22).compress(data).length;
            assertTrue(compressed < deflated, name + ": " + compressed + " against GZIP " + deflated);
        }
    }

    @Test
    void testTheCompressorHonoursOffsets() {
        // Bytes before and after the range change neither the output nor where it is written.
        final var data = Corpus.read("canterbury/alice29.txt");
        final var expected = CODEC.compress(Arrays.copyOfRange(data, 1000, 60_000));
        final var output = new byte[7 + CODEC.bound(59_000) + 5];
        Arrays.fill(output, (byte) 0x5A);
        final var count = CODEC.compressor().compress(data, 1000, 59_000, output, 7);
        assertArrayEquals(expected, Arrays.copyOfRange(output, 7, 7 + count));
        for (var i = 7 + count; i < output.length; i++) {
            assertEquals(0x5A, output[i], "byte " + i + " after the output");
        }
        // The bytes before the range match the range itself, so a match reaching before it would be taken.
        final var run = new byte[2000];
        Arrays.fill(run, (byte) 'a');
        final var bytes = new byte[CODEC.bound(1000)];
        final var size = CODEC.compressor().compress(run, 1000, 1000, bytes, 0);
        assertArrayEquals(CODEC.compress(Arrays.copyOf(run, 1000)), Arrays.copyOf(bytes, size));
    }

    @Test
    void testAReusedCompressorGivesTheSameOutput() {
        final var compressor = CODEC.compressor();
        final var data = Corpus.read("html");
        final var first = new byte[CODEC.bound(data.length)];
        final var second = new byte[CODEC.bound(data.length)];
        final var count = compressor.compress(data, 0, data.length, first, 0);
        assertEquals(count, compressor.compress(data, 0, data.length, second, 0));
        assertArrayEquals(first, second);
    }

    @Test
    void testAReusedCompressorMatchesAFreshOneOverMixedInputs() {
        // The same text again and again, at offsets and sizes that differ, so history kept from an earlier call
        // would be matched if it were not ignored.
        final var data = Corpus.read("canterbury/alice29.txt");
        final int[][] ranges = {{0, 100_000}, {5, 10}, {0, 0}, {70_000, 70_000}, {1, 1}, {3, 140_000}, {0, 300},
            {148_000, 481}, {20_000, 64 << 10}, {0, data.length}};
        for (final var level : new int[] {1, 4, 6, 11}) {
            for (final var window : new int[] {10, 16, 22}) {
                final var codec = new BrotliCodec(BrotliOptions.defaults().withLevel(level).withWindow(window));
                final var compressor = codec.compressor();
                for (final var range : ranges) {
                    final var expected = codec.compress(Arrays.copyOfRange(data, range[0], range[0] + range[1]));
                    final var output = new byte[codec.bound(range[1])];
                    final var count = compressor.compress(data, range[0], range[1], output, 0);
                    assertArrayEquals(expected, Arrays.copyOf(output, count),
                            "level " + level + ", window " + window + ", range " + Arrays.toString(range));
                }
            }
        }
    }

    @Test
    void testStreamsDeclareTheWindowTheEncoderUses() throws IOException {
        // WBITS 18-24 are the low four bits 1 | (WBITS - 17) << 1 of the first byte (section 9.1); the match finder
        // reaches back at most 1MB, so a larger configured window is declared as 20.
        final var data = Corpus.read("canterbury/alice29.txt");
        final int[][] cases = {{18, 18}, {20, 20}, {22, 20}, {24, 20}};
        for (final var test : cases) {
            final var codec = codec(6, test[0]);
            final var expected = 1 | (test[1] - 17) << 1;
            assertEquals(expected, codec.compress(data)[0] & 0xF, "window " + test[0]);
            final var sink = new ByteArrayOutputStream();
            try (var stream = codec.output(sink)) {
                stream.write(data);
            }
            assertEquals(expected, sink.toByteArray()[0] & 0xF, "stream, window " + test[0]);
        }
    }

    @Test
    void testBoundRejectsWhatCannotBeBounded() {
        assertThrows(IllegalArgumentException.class, () -> CODEC.bound(-1));
        assertThrows(IllegalArgumentException.class, () -> CODEC.bound(Integer.MAX_VALUE));
    }

    @Test
    void testCorruptStreamsNeverThrow() {
        // Small samples: each mutation is decoded three times, and the fuzz profile runs a million.
        Fuzz.check(CODEC, Limits.DEFAULT, Fuzz.samples(CODEC, List.of(Arrays.copyOf(Corpus.read(
                "canterbury/alice29.txt"), 16_384), Arrays.copyOf(Corpus.read("house.jpg"), 8192), Corpus.random(3000),
                new byte[0], new byte[20_000])));
    }

    @Test
    @Tag("interop")
    void testTheBrotliToolDecodesOurOutput() {
        Tools.require("brotli");
        for (final var level : new int[] {1, 4, 6, 11}) {
            for (final var window : WINDOWS) {
                final var codec = codec(level, window);
                for (final var name : Corpus.names()) {
                    if (name.startsWith("large/") && level > 6) {
                        continue;
                    }
                    final var data = Corpus.read(name);
                    assertArrayEquals(data, Tools.run(codec.compress(data), "brotli", "-d", "-c"),
                            name + " level " + level + " window " + window);
                }
            }
        }
        for (final var entry : Corpus.edges().entrySet()) {
            assertArrayEquals(entry.getValue(), Tools.run(CODEC.compress(entry.getValue()), "brotli", "-d", "-c"),
                    entry.getKey());
        }
    }
}
