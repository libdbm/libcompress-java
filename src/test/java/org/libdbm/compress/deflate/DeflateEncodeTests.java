package org.libdbm.compress.deflate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.support.Corpus;

/** DEFLATE encoding: round trips at every level, zlib compatibility and ratio, and deep Huffman trees. */
class DeflateEncodeTests {

    private static DeflateCodec codec(final int level) {
        return new DeflateCodec(DeflateOptions.defaults().withLevel(level));
    }

    static byte[] inflate(final byte[] compressed) {
        final var inflater = new Inflater(true);
        // In nowrap mode zlib needs one dummy byte after the stream (see Inflater(boolean)).
        inflater.setInput(Arrays.copyOf(compressed, compressed.length + 1));
        final var output = new ByteArrayOutputStream();
        final var buffer = new byte[65536];
        try {
            while (!inflater.finished()) {
                final var count = inflater.inflate(buffer);
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    throw new AssertionError("zlib needs more input");
                }
                output.write(buffer, 0, count);
            }
        } catch (final DataFormatException error) {
            throw new AssertionError("zlib rejected the stream", error);
        } finally {
            inflater.end();
        }
        return output.toByteArray();
    }

    @Test
    void testEveryLevelRoundTripsAndZlibReadsIt() {
        for (var level = 1; level <= 9; level++) {
            final var codec = codec(level);
            for (final var name : List.of("canterbury/alice29.txt", "kppkn.gtb", "house.jpg", "html", "empty.txt",
                    "artificial/aaa.txt", "random.bin", "calgary/obj2")) {
                final var data = Corpus.read(name);
                final var compressed = codec.compress(data);
                assertArrayEquals(data, codec.decompress(compressed).value(), name + " level " + level);
                assertArrayEquals(data, inflate(compressed), name + " level " + level);
            }
            for (final var entry : Corpus.edges().entrySet()) {
                assertArrayEquals(entry.getValue(), inflate(codec.compress(entry.getValue())),
                        entry.getKey() + " level " + level);
            }
        }
    }

    @Test
    void testTheCorpusRoundTripsAtTheDefaultLevel() {
        final var codec = new DeflateCodec();
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, inflate(codec.compress(data)), name);
        }
    }

    @Test
    void testTokenBuffersAreNotReadPastTheirCount() {
        // A block of noise fills the token buffer; the zeros after it need few tokens, so a writer that read past
        // the count would emit stale literals.
        final var data = new ByteArrayOutputStream();
        data.writeBytes(Corpus.random(70_000));
        data.writeBytes(new byte[70_000]);
        data.writeBytes("deflate edge cases ".repeat(150).getBytes());
        for (final var level : new int[] {1, 6}) {
            assertArrayEquals(data.toByteArray(), inflate(codec(level).compress(data.toByteArray())), "level " + level);
        }
    }

    @Test
    void testADeepHuffmanTreeStaysDecodable() {
        // Fibonacci literal frequencies, shuffled so there are no matches: the unconstrained tree passes 15 bits.
        final var frequencies = new int[26];
        frequencies[0] = 1;
        frequencies[1] = 1;
        for (var i = 2; i < frequencies.length; i++) {
            frequencies[i] = frequencies[i - 1] + frequencies[i - 2];
        }
        final var literals = new ByteArrayOutputStream();
        for (var symbol = 0; symbol < frequencies.length; symbol++) {
            for (var i = 0; i < Math.min(frequencies[symbol], 3000); i++) {
                literals.write(symbol * 9);
            }
        }
        final var data = literals.toByteArray();
        final var random = new Random(26);
        for (var i = data.length - 1; i > 0; i--) {
            final var j = random.nextInt(i + 1);
            final var swap = data[i];
            data[i] = data[j];
            data[j] = swap;
        }
        assertArrayEquals(data, inflate(new DeflateCodec().compress(data)));
    }

    @Test
    void testEveryLevelIsWithinHalfAPercentOfZlib() {
        for (final var level : new int[] {1, 6, 9}) {
            var ours = 0L;
            var zlib = 0L;
            for (final var name : List.of("canterbury/alice29.txt", "large/world192.txt", "geo.protodata",
                    "kppkn.gtb", "html")) {
                final var data = Corpus.read(name);
                ours += codec(level).compress(data).length;
                zlib += DeflateDecodeTests.zlib(data, level).length;
            }
            assertTrue(ours <= zlib * 1.005, "level " + level + ": " + ours + " against zlib " + zlib);
        }
    }

    @Test
    void testWritesNoGzipHeader() {
        final var compressed = new DeflateCodec().compress("no header here".getBytes());
        assertTrue(compressed[0] != 0x1F || compressed[1] != (byte) 0x8B);
    }
}
