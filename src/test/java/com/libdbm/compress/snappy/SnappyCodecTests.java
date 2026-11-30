package com.libdbm.compress.snappy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.snappy.internal.Decoder;
import com.libdbm.compress.support.Aircompressor;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;

/**
 * Raw Snappy blocks: round trips, copy encoding, compression ratios, compatibility with aircompressor, declared
 * lengths, limits, validation and malformed input.
 */
class SnappyCodecTests {

    private static final SnappyCodec RAW = new SnappyCodec();

    private static byte[] bytes(final int... values) {
        final var output = new byte[values.length];
        for (var i = 0; i < values.length; i++) {
            output[i] = (byte) values[i];
        }
        return output;
    }

    private static void roundTrip(final byte[] data, final String label) {
        final var compressed = RAW.compress(data);
        assertArrayEquals(data, RAW.decompress(compressed).value(), label);
        assertArrayEquals(data, RAW.decompress(compressed, data.length).value(), label);
    }

    @Test
    void testDecompressesTheStoredFixtures() {
        for (final var name : List.of("html", "zeros.bin", "random.bin", "empty.txt", "canterbury/alice29.txt",
                "calgary/paper1", "artificial/aaa.txt", "artificial/alphabet.txt")) {
            assertArrayEquals(Corpus.read(name), RAW.decompress(Corpus.fixture("snappy/" + name + ".snappy"))
                    .value(), name);
        }
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCases() {
        for (final var name : Corpus.names()) {
            roundTrip(Corpus.read(name), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            roundTrip(entry.getValue(), entry.getKey());
        }
    }

    @Test
    void testA66ByteCopyIsSplit60Plus6() {
        final var noise = Corpus.random(20, 9);
        final var data = new byte[86];
        for (var i = 0; i < data.length; i++) {
            data[i] = noise[i % 20];
        }
        final var compressed = RAW.compress(data);
        assertEquals(1 + 21 + 5, compressed.length);
        assertArrayEquals(data, RAW.decompress(compressed).value());
    }

    @Test
    void testLongCopiesRoundTripAtEverySplit() {
        for (var length = 60; length < 200; length++) {
            final var half = Corpus.random(length, length);
            final var data = new ByteArrayOutputStream();
            data.writeBytes(half);
            data.writeBytes(half);
            data.writeBytes(Corpus.random(20, 1));
            roundTrip(data.toByteArray(), "length " + length);
        }
    }

    @Test
    void testEmptyDataIsJustTheVarintZero() {
        assertArrayEquals(new byte[] {0}, RAW.compress(new byte[0]));
        assertEquals(0, RAW.decompress(new byte[] {0}).value().length);
    }

    @Test
    void testHighlyCompressibleDataShrinksBelowHalf() {
        final var data = new byte[100_000];
        Arrays.fill(data, (byte) 'a');
        assertTrue(RAW.compress(data).length < data.length / 2);
    }

    @Test
    void testMeetsTheCompressionRatioFloorsOnTheCorpus() {
        for (final var entry : Map.of("canterbury/alice29.txt", 38.0, "calgary/paper1", 43.0, "large/bible.txt",
                47.0).entrySet()) {
            final var data = Corpus.read(entry.getKey());
            final var savings = (data.length - RAW.compress(data).length) * 100.0 / data.length;
            assertTrue(savings >= entry.getValue(), entry.getKey() + ": " + savings + "% below the floor");
        }
    }

    @Test
    void testAircompressorDecodesOurBlocksAndWeDecodeItsBlocks() {
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, Aircompressor.SNAPPY.decompress(RAW.compress(data), data.length), name);
            assertArrayEquals(data, RAW.decompress(Aircompressor.SNAPPY.compress(data)).value(), name);
        }
    }

    @Test
    void testADeclaredLengthBeyondTheMaximumExpansionIsRejected() {
        final var error = RAW.decompress(bytes(0x80, 0x80, 0x80, 0x60, 0x00)).error();
        assertEquals(Kind.FORMAT, error.kind());
        assertTrue(error.message().contains("maximum expansion"), error.message());
    }

    @Test
    void testADeclaredLengthPast32BitsIsAFormatError() {
        // 2^32, in five bytes: Snappy lengths are 32-bit, so this is corrupt rather than over the limit.
        final var wide = RAW.decompress(bytes(0x80, 0x80, 0x80, 0x80, 0x10, 0x00)).error();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Snappy length prefix exceeds 32 bits"), wide);
        // 2^31 fits in 32 bits, but not in the 256MB limit.
        assertEquals(Kind.LIMIT, RAW.decompress(bytes(0x80, 0x80, 0x80, 0x80, 0x08, 0x00)).error().kind());
    }

    @Test
    void testADeclaredLengthDoesNotSizeTheOutputBeyondTheMaximumExpansion() {
        // 200MB declared before a 1-byte body: the first buffer is sized by what the body can produce.
        assertEquals(21, Decoder.hint(bytes(0x80, 0x80, 0x80, 0x60, 0x00)));
        assertEquals(10, Decoder.hint(RAW.compress(new byte[10])));
    }

    @Test
    void testDecodesAStreamAtTheMaximumExpansionRatio() {
        final var copies = 2000;
        final var declared = 1 + 64 * copies;
        final var stream = new ByteArrayOutputStream();
        for (var value = declared; ; value >>= 7) {
            if (value < 0x80) {
                stream.write(value);
                break;
            }
            stream.write((value & 0x7F) | 0x80);
        }
        stream.write(0x00);
        stream.write(0x41);
        for (var i = 0; i < copies; i++) {
            stream.writeBytes(bytes(0xFE, 0x01, 0x00));
        }
        final var expected = new byte[declared];
        Arrays.fill(expected, (byte) 0x41);
        assertArrayEquals(expected, RAW.decompress(stream.toByteArray()).value());
    }

    @Test
    void testTheLimitIsEnforced() {
        final var compressed = RAW.compress(new byte[10_000]);
        assertEquals(Kind.LIMIT, new SnappyCodec(SnappyOptions.defaults().withLimit(100)).decompress(compressed)
                .error().kind());
        assertEquals(Kind.LIMIT, RAW.decompress(bytes(0x80, 0x80, 0x80, 0x80, 0x04, 0x00)).error().kind());
        // A tiny block claiming exactly Limits.DEFAULT (256MB) fails expansion check immediately as FORMAT, not LIMIT.
        assertEquals(Kind.FORMAT, RAW.decompress(bytes(0x80, 0x80, 0x80, 0x80, 0x01, 0x00)).error().kind());
        assertThrows(IllegalArgumentException.class, () -> RAW.bound(Integer.MAX_VALUE));
    }

    @Test
    void testMalformedBlocksAreFormatErrors() {
        final var cases = List.of(new byte[0], bytes(0x80), bytes(0x80, 0x80, 0x80, 0x80, 0x80, 0x01),
                bytes(0x05, 0x24, 0x01, 0x02, 0x03), bytes(0x10, 0xF0), bytes(0x80, 0x01, 0xF4, 0x10),
                bytes(0x80, 0x08, 0xF8, 0x10, 0x00), bytes(0x80, 0x40, 0xFC, 0x10, 0x00, 0x00),
                bytes(0x05, 0x00, 0x41, 0x01), bytes(0x05, 0x00, 0x41, 0x02, 0xFF), bytes(0x05, 0x00, 0x41, 0x02),
                bytes(0x0A, 0x00, 0x41, 0x03, 0xFF, 0xFF, 0xFF, 0x7F), bytes(0x10, 0x00, 0x41, 0x03, 0x01, 0x00),
                bytes(0x08, 0x00, 0x41, 0x05), bytes(0x10, 0x04, 0x41, 0x42), bytes(0x02, 0x08, 0x41, 0x42, 0x43));
        for (var i = 0; i < cases.size(); i++) {
            final var result = RAW.decompress(cases.get(i));
            assertFalse(result.ok(), "case " + i);
            assertEquals(Kind.FORMAT, result.error().kind(), "case " + i + ": " + result.error());
        }
    }

    @Test
    void testOutputShorterOrLongerThanTheSizeIsRejected() {
        final var compressed = RAW.compress(Corpus.read("canterbury/fields.c"));
        final var size = Corpus.read("canterbury/fields.c").length;
        assertEquals(Kind.FORMAT, RAW.decompress(compressed, size + 1).error().kind());
        assertEquals(Kind.LIMIT, RAW.decompress(compressed, size - 1).error().kind());
    }

    @Test
    void testOptionsRejectWhatTheCodecRejects() {
        final var defaults = SnappyOptions.defaults();
        assertEquals(new SnappyOptions(SnappyFormat.RAW, 65536, Limits.DEFAULT, Limits.BUFFER), defaults);
        assertThrows(IllegalArgumentException.class, () -> defaults.withChunk(0));
        assertThrows(IllegalArgumentException.class, () -> defaults.withChunk(65537));
        assertThrows(IllegalArgumentException.class, () -> defaults.withLimit(-1));
        assertThrows(IllegalArgumentException.class, () -> defaults.withBuffer(-1));
    }

    @Test
    void testTheDecoderNeverWritesBeyondTheCapacity() {
        final var original = Corpus.read("canterbury/alice29.txt");
        final var block = RAW.compress(original);
        for (final var capacity : new int[] {original.length, original.length + 100}) {
            final var output = new byte[capacity + 64];
            Arrays.fill(output, (byte) 0x5A);
            RAW.decompressor().decompress(block, 0, block.length, output, 32, capacity);
            for (var i = 0; i < 32; i++) {
                assertEquals(0x5A, output[i]);
                assertEquals(0x5A, output[32 + capacity + i]);
            }
        }
    }

    @Test
    void testTheEncoderNeverWritesBeyondTheBound() {
        // 62-byte literals, each with a 2-byte header, between 4-byte copies 4096 bytes back, the shape that grows
        // the output most past the input; incompressible input; and text, at sizes around the block boundaries.
        final var shaped = new byte[70_000];
        final var random = Corpus.random(shaped.length);
        for (var at = 0; at + 66 <= shaped.length; at += 66) {
            System.arraycopy(random, at, shaped, at, 62);
            if (at >= 4096) {
                System.arraycopy(shaped, at - 4096, shaped, at + 62, 4);
            }
        }
        final var compressor = RAW.compressor();
        for (final var data : List.of(shaped, random, Corpus.read("canterbury/alice29.txt"))) {
            for (final var length : new int[] {0, 1, 15, 16, 17, 33, 100, 4097, 65536, 65537, data.length}) {
                final var size = Math.min(length, data.length);
                final var bound = RAW.bound(size);
                final var output = new byte[bound + 64];
                Arrays.fill(output, (byte) 0x5A);
                final var count = compressor.compress(data, 0, size, output, 32);
                assertTrue(count <= bound);
                for (var i = 0; i < 32; i++) {
                    assertEquals(0x5A, output[i], "length " + size);
                    assertEquals(0x5A, output[32 + bound + i], "length " + size);
                }
                assertArrayEquals(Arrays.copyOf(data, size), RAW.decompress(Arrays.copyOfRange(output, 32,
                        32 + count)).value(), "length " + size);
            }
        }
    }

    @Test
    void testCorruptBlocksNeverThrow() {
        Fuzz.check(RAW, Limits.DEFAULT, Fuzz.samples(RAW, List.of(Corpus.read("canterbury/alice29.txt"),
                Corpus.read("kppkn.gtb"), Corpus.random(3000), new byte[5000], new byte[0])));
    }
}
