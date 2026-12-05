package com.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.snappy.SnappyCodec;
import com.libdbm.compress.snappy.SnappyFormat;
import com.libdbm.compress.snappy.SnappyOptions;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.zstd.ZSTDCodec;

/** Encoding streams over sinks that fail. */
class SinkTests {

    private static final List<Codec> CODECS = List.of(new LZ4Codec(),
            new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED)), new ZSTDCodec(),
            new GZIPCodec(), new BrotliCodec());

    /** Throws from the first write, then accepts every write. */
    private static class Flaky extends OutputStream {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private boolean failed;
        private boolean closed;

        /** The failure of the first write. */
        void fail() throws IOException {
            throw new IOException("flaky sink");
        }

        @Override
        public void write(final int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(final byte[] data, final int offset, final int length) throws IOException {
            if (!failed) {
                failed = true;
                fail();
            }
            bytes.write(data, offset, length);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Throws an unchecked exception from the first write, then accepts every write. */
    private static final class Unchecked extends Flaky {

        @Override
        void fail() {
            throw new UncheckedIOException(new IOException("unchecked sink"));
        }
    }

    @Test
    void testASinkFailureStaysFailedOnceTheSinkRecovers() {
        for (final var codec : CODECS) {
            check(codec, new Flaky(), Corpus.read("canterbury/alice29.txt"));
        }
    }

    @Test
    void testAnUncheckedSinkFailureStaysFailedOnceTheSinkRecovers() {
        // Large enough that every codec writes to the sink before close, so later writes follow the failure.
        final var random = new byte[8 << 20];
        new Random(7).nextBytes(random);
        for (final var codec : CODECS) {
            check(codec, new Unchecked(), random);
        }
    }

    private static void check(final Codec codec, final Flaky sink, final byte[] data) {
        final var output = codec.output(sink);
        var failed = false;
        for (var offset = 0; offset < data.length; offset += 65536) {
            final var start = offset;
            final var chunk = Arrays.copyOfRange(data, start, Math.min(data.length, start + 65536));
            if (failed) {
                assertThrows(IOException.class, () -> output.write(chunk), codec.name());
            } else {
                try {
                    output.write(chunk);
                } catch (final IOException | UncheckedIOException error) {
                    failed = true;
                }
            }
        }
        // Whether the failure came from a write or from the trailer, close reports it: a buffering stream meets the
        // sink only in close, so an unchecked sink failure comes out of close unchanged.
        if (sink instanceof Unchecked) {
            assertThrows(Exception.class, output::close, codec.name());
        } else {
            assertThrows(IOException.class, output::close, codec.name());
        }
        assertTrue(sink.closed, codec.name());
    }
}
