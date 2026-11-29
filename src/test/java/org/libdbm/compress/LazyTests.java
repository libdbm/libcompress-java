package org.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.brotli.BrotliCodec;
import org.libdbm.compress.deflate.GZIPCodec;
import org.libdbm.compress.lz4.LZ4Codec;
import org.libdbm.compress.snappy.SnappyCodec;
import org.libdbm.compress.snappy.SnappyFormat;
import org.libdbm.compress.snappy.SnappyOptions;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.zstd.ZSTDCodec;

/** Decoding streams decode about one block per read, and decode what they hold before reading the source again. */
class LazyTests {

    /** A stream codec and the most output one of its blocks can hold. */
    private record Case(Codec codec, int block) {
    }

    private static final List<Case> CASES = List.of(
            new Case(new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED)), 1 << 16),
            new Case(new LZ4Codec(), 4 << 20), new Case(new ZSTDCodec(), 1 << 17), new Case(new BrotliCodec(), 1 << 18),
            // GZIP decodes through a fixed 128KB window (four DEFLATE windows) and offers what one pass fills.
            new Case(new GZIPCodec(), 1 << 17));

    /** Serves {@code bytes}, and fails if read again once they have all been served. */
    private static final class Strict extends InputStream {

        private final byte[] bytes;
        private int position;

        Strict(final byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read() throws IOException {
            final var single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(final byte[] buffer, final int offset, final int length) throws IOException {
            if (position == bytes.length) {
                throw new IOException("read again after all " + bytes.length + " bytes were served");
            }
            final var count = Math.min(length, bytes.length - position);
            System.arraycopy(bytes, position, buffer, offset, count);
            position += count;
            return count;
        }
    }

    @Test
    void testOneReadBuffersAtMostOneBlock() throws IOException {
        final var zeros = new byte[32 << 20];
        for (final var test : CASES) {
            final var compressed = test.codec().compress(zeros);
            try (var stream = test.codec().input(new ByteArrayInputStream(compressed))) {
                assertEquals(0, stream.read());
                final var buffered = stream.available();
                assertTrue(buffered < test.block(), test.codec().name() + " buffered " + buffered + " bytes");
            }
        }
    }

    @Test
    void testPendingBlocksAreDecodedBeforeTheSourceIsReadAgain() throws IOException {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var test : CASES) {
            final var compressed = test.codec().compress(data);
            try (var stream = test.codec().input(new Strict(compressed))) {
                assertArrayEquals(data, stream.readNBytes(data.length), test.codec().name());
            }
        }
    }

    @Test
    void testManyBlocksBufferedAtTheEndAllDrain() throws IOException {
        final var zeros = new byte[8 << 20];
        Arrays.fill(zeros, 0, 1000, (byte) 7);
        for (final var test : CASES) {
            final var compressed = test.codec().compress(zeros);
            try (var stream = test.codec().input(new ByteArrayInputStream(compressed))) {
                assertArrayEquals(zeros, stream.readAllBytes(), test.codec().name());
            }
        }
    }

    @Test
    void testATruncatedStreamStillFailsAfterItsWholeBlocks() {
        final var zeros = new byte[1 << 20];
        for (final var test : CASES) {
            final var compressed = test.codec().compress(zeros);
            final var cut = Arrays.copyOf(compressed, compressed.length - 1);
            assertThrows(CompressionException.class, () -> {
                try (var stream = test.codec().input(new ByteArrayInputStream(cut))) {
                    stream.readAllBytes();
                }
            }, test.codec().name());
        }
    }
}
