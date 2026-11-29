package org.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.brotli.BrotliCodec;
import org.libdbm.compress.deflate.GZIPCodec;
import org.libdbm.compress.internal.DecodingStream;
import org.libdbm.compress.lz4.LZ4Codec;
import org.libdbm.compress.snappy.SnappyCodec;
import org.libdbm.compress.snappy.SnappyFormat;
import org.libdbm.compress.snappy.SnappyOptions;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Streaming;
import org.libdbm.compress.zstd.ZSTDCodec;

/** Decoding streams over sources that return 0 from {@code read}, which {@link InputStream} does not allow. */
class SourceTests {

    private static final List<Codec> CODECS = List.of(new LZ4Codec(),
            new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED)), new ZSTDCodec(),
            new GZIPCodec(), new BrotliCodec());

    /** Returns 0 from every read. */
    private static final class Stalled extends InputStream {

        @Override
        public int read() {
            return 0;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) {
            return 0;
        }
    }

    /** Returns 0 from the first {@code stalls} reads, then the bytes of {@code source}. */
    private static final class Late extends InputStream {

        private final InputStream source;
        private int stalls;

        Late(final InputStream source, final int stalls) {
            this.source = source;
            this.stalls = stalls;
        }

        @Override
        public int read() throws IOException {
            return source.read();
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) throws IOException {
            if (stalls > 0) {
                stalls--;
                return 0;
            }
            return source.read(bytes, offset, length);
        }
    }

    /** Returns 0 from every other read, and one byte of {@code source} from the rest. */
    private static final class Hesitant extends InputStream {

        private final InputStream source;
        private boolean stall;

        Hesitant(final InputStream source) {
            this.source = source;
        }

        @Override
        public int read() throws IOException {
            return source.read();
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) throws IOException {
            stall = !stall;
            return stall ? 0 : source.read(bytes, offset, Math.min(1, length));
        }
    }

    @Test
    void testASourceThatAlwaysReturnsZeroFails() {
        for (final var codec : CODECS) {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThrows(IOException.class, () -> {
                try (var stream = codec.input(new Stalled())) {
                    stream.readAllBytes();
                }
            }, codec.name()), codec.name());
        }
    }

    @Test
    void testASourceThatSometimesReturnsZeroStillDecodes() throws IOException {
        final var data = Corpus.read("canterbury/fields.c");
        for (final var codec : CODECS) {
            final var compressed = Streaming.compress(codec, List.of(data));
            try (var stream = codec.input(new Hesitant(new ByteArrayInputStream(compressed)))) {
                assertArrayEquals(data, stream.readAllBytes(), codec.name());
            }
        }
    }

    @Test
    void testAStalledSourceStaysFailedOnceItRecovers() throws IOException {
        final var data = Corpus.read("canterbury/fields.c");
        for (final var codec : CODECS) {
            final var compressed = Streaming.compress(codec, List.of(data));
            try (var stream = codec.input(new Late(new ByteArrayInputStream(compressed), DecodingStream.STALLS))) {
                final var first = assertThrows(IOException.class, () -> stream.read(new byte[4096]), codec.name());
                final var second = assertThrows(IOException.class, () -> stream.read(new byte[4096]), codec.name());
                assertEquals(first.getMessage(), second.getMessage(), codec.name());
            }
        }
    }
}
