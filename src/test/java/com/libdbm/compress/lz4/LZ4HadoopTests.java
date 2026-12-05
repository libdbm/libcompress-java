package com.libdbm.compress.lz4;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.lz4.internal.Hadoop;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Pages;

/** The Hadoop LZ4 block format: Parquet pages, round trips, block and chunk framing, limits and corrupt input. */
class LZ4HadoopTests {

    private static final LZ4Codec HADOOP = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.HADOOP));
    private static final LZ4Codec RAW = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW));

    private static long crc(final byte[] bytes) {
        final var crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** Outer blocks of {@code chunks}: each entry is one outer block of one or more chunks. */
    private static byte[] frame(final List<List<byte[]>> blocks) {
        final var buffer = ByteBuffer.allocate(1 << 20);
        for (final var chunks : blocks) {
            buffer.putInt(chunks.stream().mapToInt(chunk -> chunk.length).sum());
            for (final var chunk : chunks) {
                final var block = RAW.compress(chunk);
                buffer.putInt(block.length);
                buffer.put(block);
            }
        }
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    @Test
    void testParquetHadoopPagesDecodeWithAndWithoutTheSize() {
        final var files = Map.of(
                "hadoop_lz4_compressed", List.of(new long[] {16, 0x548961AEL}, new long[] {3, 0xDC18ACCDL},
                        new long[] {14, 0x7D631FC6L}, new long[] {3, 0x357B09F8L}, new long[] {24, 0x8BCE8185L},
                        new long[] {10, 0x4A658545L}),
                "hadoop_lz4_compressed_larger", List.<long[]>of(new long[] {400_000, 0x1A4A4A70L}));
        for (final var entry : files.entrySet()) {
            final var pages = Pages.read(Corpus.fixture("parquet/" + entry.getKey() + ".parquet"));
            assertEquals(entry.getValue().size(), pages.size(), entry.getKey());
            for (var i = 0; i < pages.size(); i++) {
                final var page = pages.get(i);
                final var bytes = HADOOP.decompress(page.data(), page.size()).value();
                assertEquals(entry.getValue().get(i)[0], page.size(), entry.getKey() + " page " + i);
                assertEquals(entry.getValue().get(i)[1], crc(bytes), entry.getKey() + " page " + i);
                assertArrayEquals(bytes, HADOOP.decompress(page.data()).value(), entry.getKey() + " page " + i);
            }
        }
    }

    @Test
    void testABlockDeclaringZeroBytesMayNotDecodeAny() {
        final var block = RAW.compress(Corpus.random(500, 3));
        final var data = ByteBuffer.allocate(8 + block.length).putInt(0).putInt(block.length).put(block).array();
        assertEquals(Kind.FORMAT, HADOOP.decompress(data).error().kind());
    }

    @Test
    void testBareBlockPagesDecodeAsOneRawBlock() {
        // Older parquet-cpp wrote Parquet's LZ4 codec as one raw block, with no Hadoop framing.
        final var pages = Pages.read(Corpus.fixture("parquet/non_hadoop_lz4_compressed.parquet"));
        assertFalse(pages.isEmpty());
        for (final var page : pages) {
            final var expected = RAW.decompress(page.data(), page.size()).value();
            assertArrayEquals(expected, HADOOP.decompress(page.data(), page.size()).value());
            assertArrayEquals(expected, HADOOP.decompress(page.data()).value());
        }
    }

    @Test
    void testARawBlockReadAsAHugeHadoopBlockStillDecodesAsRaw() {
        // The raw block starts F8 20 07 09 00 00 00 05: as Hadoop framing, a 4GB block whose first chunk of 5 bytes
        // fits the input. The declared size fails the limit, which must not stop the raw decode.
        final var data = new byte[64];
        data[0] = 7;
        data[1] = 9;
        data[5] = 5;
        System.arraycopy(Corpus.random(40, 1), 0, data, 6, 40);
        final var block = RAW.compress(data);
        assertArrayEquals(new byte[] {(byte) 0xF8, 0x20, 7, 9, 0, 0, 0, 5}, Arrays.copyOf(block, 8));
        assertArrayEquals(data, HADOOP.decompress(block, data.length).value());
        assertArrayEquals(data, HADOOP.decompress(block).value());
    }

    @Test
    void testInputThatIsNeitherFramingKeepsTheHadoopError() {
        final var data = frame(List.of(List.of(Corpus.read("canterbury/fields.c"))));
        final var truncated = Arrays.copyOf(data, data.length - 1);
        assertEquals(Kind.FORMAT, RAW.decompress(truncated).error().kind());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Hadoop LZ4 chunk extends past the input"),
                HADOOP.decompress(truncated).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Hadoop LZ4 chunk extends past the input"),
                HADOOP.decompress(truncated, Corpus.read("canterbury/fields.c").length).error());
    }

    @Test
    void testAHugeLengthWhoseChunkDoesNotFitIsAFormatError() {
        // Read as Hadoop framing, these bytes declare 2GB in a chunk longer than the input; as a raw block, they are
        // invalid too. Neither is a limit a larger buffer could pass.
        final var data = new byte[] {0x7F, 0, 0, 0, 0, 0, 0x10, 0, 1, 2, 3, 4};
        assertEquals(new ErrorDetails(Kind.FORMAT, "Hadoop LZ4 chunk extends past the input"),
                HADOOP.decompress(data).error());
        assertEquals(Kind.FORMAT, RAW.decompress(data).error().kind());
    }

    @Test
    void testRoundTripsTheCorpusAndTheEdgeCases() {
        for (final var name : Corpus.names()) {
            final var original = Corpus.read(name);
            assertArrayEquals(original, HADOOP.decompress(HADOOP.compress(original)).value(), name);
        }
        for (final var entry : Corpus.edges().entrySet()) {
            assertArrayEquals(entry.getValue(), HADOOP.decompress(HADOOP.compress(entry.getValue()),
                    entry.getValue().length).value(), entry.getKey());
        }
    }

    @Test
    void testWritesOneOuterBlockOfOneChunk() {
        final var input = Corpus.read("canterbury/fields.c");
        final var output = HADOOP.compress(input);
        final var buffer = ByteBuffer.wrap(output);
        assertEquals(input.length, buffer.getInt());
        assertEquals(output.length - 8, buffer.getInt());
        assertArrayEquals(RAW.compress(input), Arrays.copyOfRange(output, 8, output.length));
    }

    @Test
    void testDecodesSeveralBlocksOfSeveralChunks() {
        final var first = Corpus.read("canterbury/fields.c");
        final var second = Corpus.read("canterbury/grammar.lsp");
        final var third = Corpus.random(1000);
        final var data = frame(List.of(List.of(first, second), List.of(third), List.of(new byte[0])));
        final var expected = ByteBuffer.allocate(first.length + second.length + third.length).put(first).put(second)
                .put(third).array();
        assertArrayEquals(expected, HADOOP.decompress(data).value());
        assertArrayEquals(expected, HADOOP.decompress(data, expected.length).value());
    }

    @Test
    void testFramingErrorsAreFormatErrors() {
        assertEquals(new ErrorDetails(Kind.FORMAT, "Empty LZ4 input"), HADOOP.decompress(new byte[0]).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Truncated Hadoop LZ4 length"),
                HADOOP.decompress(new byte[] {0, 0, 0}).error());
        final var data = frame(List.of(List.of(Corpus.read("canterbury/fields.c"))));
        assertEquals(new ErrorDetails(Kind.FORMAT, "Hadoop LZ4 chunk extends past the input"),
                HADOOP.decompress(Arrays.copyOf(data, data.length - 1)).error());
    }

    @Test
    void testABlockBeyondTheLimitIsALimit() {
        final var data = HADOOP.compress(Corpus.read("canterbury/fields.c"));
        final var limited = new LZ4Codec(HADOOP.options().withLimit(100));
        assertEquals(new ErrorDetails(Kind.LIMIT, "Decompressed size exceeds the limit of 100 bytes"),
                limited.decompress(data).error());
        // A truncated 4-byte block claiming 256MB fails immediately as FORMAT without growing buffers.
        final var spoofed = ByteBuffer.allocate(4).putInt((int) Limits.DEFAULT).array();
        assertEquals(Kind.FORMAT, HADOOP.decompress(spoofed).error().kind());
        assertThrows(IllegalArgumentException.class, () -> HADOOP.bound(Integer.MAX_VALUE));
    }

    @Test
    void testHadoopIsABlockFormat() {
        assertThrows(UnsupportedOperationException.class, () -> HADOOP.input(null));
        assertThrows(UnsupportedOperationException.class, () -> HADOOP.output(null));
    }

    @Test
    void testCorruptBlocksNeverThrow() {
        final var inputs = List.of(Corpus.read("canterbury/alice29.txt"), Corpus.random(3000), new byte[0],
                new byte[4000]);
        Fuzz.check(HADOOP, Limits.DEFAULT, Fuzz.samples(HADOOP, inputs));
    }

    @Test
    void testTheHintIsTheDecodedSizeOfOneChunkBlocks() {
        final var data = Corpus.read("canterbury/alice29.txt");
        final var single = HADOOP.compress(data);
        assertEquals(data.length, Hadoop.hint(single));
        final var second = HADOOP.compress(Arrays.copyOf(data, 1000));
        final var joined = ByteBuffer.allocate(single.length + second.length).put(single).put(second).array();
        assertEquals(data.length + 1000, Hadoop.hint(joined));
        // Input that is not one-chunk blocks gets a guess: the decoder decides what it is.
        assertEquals(3 * 5 + 64, Hadoop.hint(new byte[] {1, 2, 3, 4, 5}));
    }
}
