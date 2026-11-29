package org.libdbm.compress.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Limits;
import org.libdbm.compress.support.Aircompressor;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Fuzz;
import org.libdbm.compress.support.Tools;

/**
 * Zstd decoding of compressed blocks on {@code zstd} tool output and aircompressor output: exact bitstream
 * consumption, limits, and malformed input.
 */
class ZSTDDecodeTests {

    private static final ZSTDCodec CODEC = new ZSTDCodec();

    @Test
    void testDecodesTheZstdToolFixtures() throws IOException {
        final var root = Corpus.FIXTURES.resolve("zstd");
        final List<String> names;
        try (Stream<Path> files = Files.walk(root)) {
            names = files.filter(path -> path.toString().endsWith(".zst")).map(path -> root.relativize(path).toString())
                    .sorted().toList();
        }
        final var checked = new ArrayList<String>();
        for (final var name : names) {
            final var stem = name.substring(0, name.length() - 4);
            final byte[] expected;
            if (Files.exists(root.resolve(stem + ".decompressed"))) {
                expected = Corpus.fixture("zstd/" + stem + ".decompressed");
            } else if (Files.exists(Corpus.ROOT.resolve(stem))) {
                expected = Corpus.read(stem);
            } else {
                continue;
            }
            assertArrayEquals(expected, CODEC.decompress(Corpus.fixture("zstd/" + name)).value(), name);
            checked.add(name);
        }
        assertFalse(checked.isEmpty());
    }

    @Test
    void testDecodesAircompressorFramesForTheCorpus() {
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            final var frame = Aircompressor.ZSTD.compress(data);
            assertArrayEquals(data, CODEC.decompress(frame).value(), name);
            assertArrayEquals(data, CODEC.decompress(frame, data.length).value(), name);
        }
    }

    @Test
    void testEveryBitstreamMustBeConsumedExactly() {
        // zstd -3 --no-check of the first 600 bytes of alice29: 4-stream Huffman literals and a sequences section.
        final var frame = Corpus.fixture("zstd/alice600_l3_nocheck.zst");
        assertArrayEquals(Arrays.copyOf(Corpus.read("canterbury/alice29.txt"), 600), CODEC.decompress(frame).value());
        // Each flip leaves exactly one defect: an unread byte, a read past the start, unread bits, an overflow on the
        // last sequence, and a sequences bitstream read past its start.
        for (final var flip : new int[][] {{10, 2}, {55, 1}, {55, 4}, {274, 0}, {282, 7}}) {
            final var mutant = frame.clone();
            mutant[flip[0]] ^= (byte) (1 << flip[1]);
            assertEquals(Kind.FORMAT, CODEC.decompress(mutant).error().kind(), Arrays.toString(flip));
        }
    }

    @Test
    void testBytesAfterAZeroSequenceCountAreRejected() {
        // One compressed block: 5 raw literals and Number_of_Sequences 0, then (in the second frame) a stray byte,
        // which zstd rejects as data corruption.
        final var frame = new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, 0x38, 0x3D, 0x00, 0x00, 0x28, 'h',
            'e', 'l', 'l', 'o', 0x00};
        assertArrayEquals("hello".getBytes(), CODEC.decompress(frame).value());
        final var stray = new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, 0x38, 0x45, 0x00, 0x00, 0x28, 'h',
            'e', 'l', 'l', 'o', 0x00, 0x00};
        assertEquals(Kind.FORMAT, CODEC.decompress(stray).error().kind());
    }

    @Test
    void testEmptyTreelessLiteralsBeforeAnyTreeAreRejected() {
        // One compressed block: a treeless literals section of size 0 with no earlier tree, then no sequences. zstd
        // rejects it, as the section refers to a tree that does not exist.
        final var frame = new byte[] {0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, 0x00, 0x38, 0x25, 0x00, 0x00, 0x03, 0x00,
            0x00, 0x00};
        assertEquals(Kind.FORMAT, CODEC.decompress(frame).error().kind());
    }

    @Test
    void testTheLimitIsEnforcedOnCompressedBlocks() {
        final var frame = Aircompressor.ZSTD.compress(Corpus.read("canterbury/alice29.txt"));
        final var limited = new ZSTDCodec(ZSTDOptions.defaults().withLimit(10_000));
        assertEquals(Kind.LIMIT, limited.decompress(frame).error().kind());
    }

    @Test
    void testCorruptFramesNeverThrow() {
        final var samples = Stream.of(Corpus.read("canterbury/alice29.txt"), Corpus.read("kppkn.gtb"),
                Corpus.random(3000), new byte[20_000]).map(data -> new Fuzz.Sample(data, Aircompressor.ZSTD
                        .compress(data))).toList();
        Fuzz.check(CODEC, Limits.DEFAULT, samples);
    }

    @Test
    @Tag("interop")
    void testDecodesTheZstdToolAtEveryLevel() {
        Tools.require("zstd");
        final var names = List.of("canterbury/alice29.txt", "kppkn.gtb", "geo.protodata", "house.jpg", "html",
                "random.bin", "zeros.bin", "artificial/aaa.txt", "calgary/obj2", "large/E.coli");
        for (var level = 1; level <= 19; level++) {
            for (final var name : names) {
                final var data = Corpus.read(name);
                final var frame = Tools.run(data, "zstd", "-c", "-q", "-" + level);
                assertArrayEquals(data, CODEC.decompress(frame).value(), name + " level " + level);
            }
        }
        for (final var options : List.of(List.of("--ultra", "-22"), List.of("-3", "--check"),
                List.of("-1", "--no-check", "--long=27"), List.of("--fast=5"), List.of("-19", "--content-size"))) {
            final var command = new ArrayList<>(List.of("zstd", "-c", "-q"));
            command.addAll(options);
            for (final var name : names) {
                final var data = Corpus.read(name);
                final var frame = Tools.run(data, command.toArray(String[]::new));
                assertArrayEquals(data, CODEC.decompress(frame).value(), name + " " + options);
            }
        }
    }

    @Test
    @Tag("interop")
    void testDecodesTheZstdToolForTheWholeCorpus() {
        Tools.require("zstd");
        for (final var name : Corpus.names()) {
            final var data = Corpus.read(name);
            assertArrayEquals(data, CODEC.decompress(Tools.run(data, "zstd", "-c", "-q", "-3")).value(), name);
        }
    }
}
