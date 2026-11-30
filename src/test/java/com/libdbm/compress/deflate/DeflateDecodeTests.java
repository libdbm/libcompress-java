package com.libdbm.compress.deflate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;

/**
 * DEFLATE decoding of streams from the JDK's zlib-backed {@link Deflater} as the independent encoder: every level and
 * strategy, stored blocks, structural errors, truncation, limits and corrupt input.
 */
class DeflateDecodeTests {

    private static final DeflateCodec CODEC = new DeflateCodec();

    /** Writes bits least significant first, as DEFLATE packs them. */
    private static final class Bits {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private int value;
        private int count;

        Bits write(final int bits, final int width) {
            for (var i = 0; i < width; i++) {
                value |= ((bits >> i) & 1) << count++;
                if (count == 8) {
                    bytes.write(value);
                    value = 0;
                    count = 0;
                }
            }
            return this;
        }

        /** Writes a Huffman code, which DEFLATE stores most significant bit first. */
        Bits code(final int code, final int width) {
            for (var i = width - 1; i >= 0; i--) {
                write((code >> i) & 1, 1);
            }
            return this;
        }

        Bits align() {
            if (count > 0) {
                bytes.write(value);
                value = 0;
                count = 0;
            }
            return this;
        }

        byte[] bytes() {
            align();
            return bytes.toByteArray();
        }
    }

    static byte[] zlib(final byte[] data, final int level) {
        final var deflater = new Deflater(level, true);
        deflater.setInput(data);
        deflater.finish();
        final var output = new ByteArrayOutputStream();
        final var buffer = new byte[65536];
        while (!deflater.finished()) {
            output.write(buffer, 0, deflater.deflate(buffer));
        }
        deflater.end();
        return output.toByteArray();
    }

    @Test
    void testDecodesZlibOutputForTheCorpusAtEveryLevel() {
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            for (final var level : new int[] {0, 1, 6, 9}) {
                final var compressed = zlib(data, level);
                assertArrayEquals(data, CODEC.decompress(compressed).value(), name + " level " + level);
                assertArrayEquals(data, CODEC.decompress(compressed, data.length).value(), name + " level " + level);
            }
        }
    }

    @Test
    void testDecodesZlibOutputForTheEdgeCasesAtEveryLevel() {
        for (final var entry : Corpus.edges().entrySet()) {
            for (var level = 0; level <= 9; level++) {
                assertArrayEquals(entry.getValue(), CODEC.decompress(zlib(entry.getValue(), level)).value(),
                        entry.getKey() + " level " + level);
            }
        }
    }

    @Test
    void testZlibHuffmanOnlyAndFilteredStrategiesDecode() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var strategy : new int[] {Deflater.HUFFMAN_ONLY, Deflater.FILTERED}) {
            final var deflater = new Deflater(6, true);
            deflater.setStrategy(strategy);
            deflater.setInput(data);
            deflater.finish();
            final var output = new ByteArrayOutputStream();
            final var buffer = new byte[65536];
            while (!deflater.finished()) {
                output.write(buffer, 0, deflater.deflate(buffer));
            }
            deflater.end();
            assertArrayEquals(data, CODEC.decompress(output.toByteArray()).value(), "strategy " + strategy);
        }
    }

    @Test
    void testStoredBlocksOfMaximumAndZeroLengthDecode() {
        final var first = new byte[65535];
        for (var i = 0; i < first.length; i++) {
            first[i] = (byte) (i * 7);
        }
        final var last = new byte[1000];
        for (var i = 0; i < last.length; i++) {
            last[i] = (byte) (i * 13);
        }
        final var bits = new Bits();
        for (final var block : List.of(first, new byte[0], last)) {
            bits.write(block == last ? 1 : 0, 1).write(0, 2).align();
            bits.write(block.length, 16).write(~block.length & 0xFFFF, 16);
            for (final var value : block) {
                bits.write(value, 8);
            }
        }
        final var expected = Arrays.copyOf(first, first.length + last.length);
        System.arraycopy(last, 0, expected, first.length, last.length);
        assertArrayEquals(expected, CODEC.decompress(bits.bytes()).value());
    }

    @Test
    void testAFixedBlockRejectsTheUnassignedDistanceCodes() {
        for (final var distance : new int[] {30, 31}) {
            // BFINAL=1, BTYPE=01, literal 'A', length code 257, the distance code, end of block.
            final var stream = new Bits().write(1, 1).write(1, 2).code(0x30 + 'A', 8).code(1, 7).code(distance, 5)
                    .write(0, 16).bytes();
            assertEquals(Kind.FORMAT, CODEC.decompress(stream).error().kind(), "distance " + distance);
        }
    }

    @Test
    void testEveryTruncationFailsCleanly() {
        final var text = new byte[3000];
        final var phrase = "deflate edge cases ".getBytes();
        for (var i = 0; i < text.length; i++) {
            text[i] = phrase[i % phrase.length];
        }
        for (final var level : new int[] {1, 6}) {
            final var compressed = zlib(text, level);
            assertArrayEquals(text, CODEC.decompress(compressed).value());
            for (var length = 0; length < compressed.length; length++) {
                final var result = CODEC.decompress(Arrays.copyOf(compressed, length));
                assertEquals(Kind.FORMAT, result.ok() ? null : result.error().kind(), "prefix of " + length);
            }
        }
    }

    @Test
    void testBytesAfterTheFinalBlockAreIgnored() {
        final var compressed = zlib("trailing".getBytes(), 6);
        final var padded = Arrays.copyOf(compressed, compressed.length + 3);
        assertArrayEquals("trailing".getBytes(), CODEC.decompress(padded).value());
        assertArrayEquals("trailing".getBytes(), CODEC.decompress(padded, 8).value());
    }

    /** What {@link Inflater} yields for {@code input}, a raw DEFLATE stream that may be truncated. */
    static byte[] inflate(final byte[] input) throws DataFormatException {
        final var inflater = new Inflater(true);
        inflater.setInput(input);
        final var output = new ByteArrayOutputStream();
        final var buffer = new byte[65536];
        while (!inflater.finished() && !inflater.needsInput()) {
            output.write(buffer, 0, inflater.inflate(buffer));
        }
        inflater.end();
        return output.toByteArray();
    }

    @Test
    void testAPartialCodecYieldsWhatATruncatedStreamHolds() throws DataFormatException {
        final var codec = new DeflateCodec(DeflateOptions.defaults().withPartial(true));
        final var text = new byte[3000];
        final var phrase = "deflate edge cases ".getBytes();
        for (var i = 0; i < text.length; i++) {
            text[i] = phrase[i % phrase.length];
        }
        for (final var level : new int[] {0, 1, 6}) {
            final var compressed = zlib(text, level);
            assertArrayEquals(text, codec.decompress(compressed).value());
            for (var length = 0; length < compressed.length; length++) {
                final var prefix = Arrays.copyOf(compressed, length);
                assertArrayEquals(inflate(prefix), codec.decompress(prefix).value(),
                        "level " + level + ", prefix of " + length);
            }
        }
    }

    @Test
    void testAPartialCodecYieldsWhatATruncatedDynamicBlockHolds() throws DataFormatException {
        final var codec = new DeflateCodec(DeflateOptions.defaults().withPartial(true));
        // A dynamic block cut inside a length code: the zero padding selects a length whose distance is invalid.
        final var cut = HexFormat.of().parseHex(
                "0de00104000000802000000000000000000000000018000000000000000000000000000000000000003855");
        assertArrayEquals("aaaa".getBytes(), inflate(cut));
        assertArrayEquals("aaaa".getBytes(), codec.decompress(cut).value());
        final var text = Arrays.copyOf(Corpus.read("canterbury/alice29.txt"), 4000);
        for (final var level : new int[] {1, 6, 9}) {
            final var compressed = zlib(text, level);
            for (var length = 0; length < compressed.length; length++) {
                final var prefix = Arrays.copyOf(compressed, length);
                assertArrayEquals(inflate(prefix), codec.decompress(prefix).value(),
                        "level " + level + ", prefix of " + length);
            }
        }
    }

    @Test
    void testAnUnassignedCodeWithAllItsBitsIsCorruptNotTruncated() {
        // A fixed block: 'a', 'a', length 3, then distance code 30, which is unassigned, as the last 5 bits.
        final var input = new Bits().write(1, 1).write(1, 2).code(0x91, 8).code(0x91, 8).code(1, 7).code(30, 5)
                .bytes();
        final var strict = CODEC.decompress(input).error();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Invalid Huffman code"), strict);
        assertEquals(strict, new DeflateCodec(DeflateOptions.defaults().withPartial(true)).decompress(input).error());
    }

    @Test
    void testAPartialCodecYieldsWhatATruncatedStoredBlockHolds() {
        final var input = new byte[] {1, 100, 0, (byte) ~100, (byte) 0xFF, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        final var codec = new DeflateCodec(DeflateOptions.defaults().withPartial(true));
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, codec.decompress(input).value());
        assertEquals(Kind.FORMAT, codec.decompress(input, 100).error().kind());
        assertEquals(Kind.LIMIT, new DeflateCodec(DeflateOptions.defaults().withPartial(true).withLimit(5))
                .decompress(input).error().kind());
    }

    @Test
    void testStructuralErrorsAreFormatErrors() {
        assertEquals(Kind.FORMAT, CODEC.decompress(new byte[0]).error().kind());
        // BTYPE=11 is reserved.
        assertEquals(new ErrorDetails(Kind.FORMAT, "Invalid block type: 3"),
                CODEC.decompress(new Bits().write(1, 1).write(3, 2).bytes()).error());
        // A stored block whose length and its complement disagree.
        assertEquals(new ErrorDetails(Kind.FORMAT, "Stored block length mismatch"),
                CODEC.decompress(new Bits().write(1, 1).write(0, 2).align().write(5, 16).write(5, 16).bytes())
                        .error());
        // A dynamic block whose code-length code is over-subscribed: all 19 lengths of 1 bit.
        final var over = new Bits().write(1, 1).write(2, 2).write(0, 5).write(0, 5).write(15, 4);
        for (var i = 0; i < 19; i++) {
            over.write(1, 3);
        }
        assertEquals(new ErrorDetails(Kind.FORMAT, "Over-subscribed Huffman code"),
                CODEC.decompress(over.bytes()).error());
    }

    /** The first 3 bytes of a final dynamic block declaring {@code 257 + hlit} and {@code 1 + hdist} codes. */
    static byte[] counts(final int hlit, final int hdist) {
        final var value = 1 | 2 << 1 | hlit << 3 | hdist << 8;
        return new byte[] {(byte) value, (byte) (value >>> 8), (byte) (value >>> 16)};
    }

    @Test
    void testTooManyLengthOrDistanceCodesAreRejected() {
        // RFC 1951 allows 257 to 286 literal and length codes; zlib also rejects distance counts 31 and 32.
        for (final var pair : new int[][] {{30, 0}, {31, 0}, {0, 30}, {0, 31}}) {
            final var error = CODEC.decompress(counts(pair[0], pair[1])).error();
            assertEquals(new ErrorDetails(Kind.FORMAT, "Too many length or distance symbols"), error,
                    Arrays.toString(pair));
        }
        // 286 and 30 are allowed: the block is only truncated.
        assertEquals(Kind.FORMAT, CODEC.decompress(counts(29, 29)).error().kind());
        assertFalse(CODEC.decompress(counts(29, 29)).error().message().contains("Too many"));
    }

    @Test
    void testATruncatedStoredBlockIsAFormatErrorAtAnySize() {
        final var input = new byte[] {1, 100, 0, (byte) ~100, (byte) 0xFF, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        assertEquals(new ErrorDetails(Kind.FORMAT, "Stored block extends past end of input"),
                CODEC.decompress(input, 5).error());
    }

    @Test
    void testTheLimitAndTheExpectedSize() {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var compressed = zlib(data, 6);
        assertEquals(Kind.LIMIT, new DeflateCodec(DeflateOptions.defaults().withLimit(1000)).decompress(compressed)
                .error().kind());
        assertEquals(Kind.LIMIT, CODEC.decompress(compressed, data.length - 1).error().kind());
        assertEquals(Kind.FORMAT, CODEC.decompress(compressed, data.length + 1).error().kind());
    }

    @Test
    void testAShortBufferFailsWithoutWritingPastItsCapacity() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var level : new int[] {1, 6, 9}) {
            final var compressed = zlib(data, level);
            final var decompressor = CODEC.decompressor();
            for (var capacity = data.length - 300; capacity <= data.length; capacity++) {
                final var output = new byte[data.length + 64];
                Arrays.fill(output, (byte) 0x5A);
                final var result = decompressor.decompress(compressed, 0, compressed.length, output, 0, capacity);
                if (capacity < data.length) {
                    assertEquals(Kind.LIMIT, result.ok() ? null : result.error().kind(), "capacity " + capacity);
                } else {
                    assertEquals(data.length, result.value());
                    assertArrayEquals(data, Arrays.copyOf(output, data.length));
                }
                for (var i = capacity; i < output.length; i++) {
                    assertEquals((byte) 0x5A, output[i], "level " + level + ", capacity " + capacity + ", byte " + i);
                }
            }
        }
    }

    @Test
    void testOptionsAndName() {
        assertEquals("DEFLATE", CODEC.name());
        assertEquals(new DeflateOptions(6, Limits.DEFAULT, false), DeflateOptions.defaults());
        assertEquals(new DeflateOptions(6, Limits.DEFAULT), DeflateOptions.defaults());
        assertFalse(isValid(0));
        assertFalse(isValid(10));
    }

    private static boolean isValid(final int level) {
        try {
            DeflateOptions.defaults().withLevel(level);
            return true;
        } catch (final IllegalArgumentException expected) {
            return false;
        }
    }

    @Test
    void testCorruptStreamsNeverThrow() {
        final var samples = List.of(Corpus.read("canterbury/alice29.txt"), Corpus.random(3000), new byte[0],
                new byte[50_000]).stream().map(data -> new Fuzz.Sample(data, zlib(data, 6))).toList();
        Fuzz.check(CODEC, Limits.DEFAULT, samples);
    }
}
