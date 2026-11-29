package org.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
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

/** Encoding streams over sinks that fail. */
class SinkTests {

    private static final List<Codec> CODECS = List.of(new LZ4Codec(),
            new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED)), new ZSTDCodec(),
            new GZIPCodec(), new BrotliCodec());

    /** Throws from the first write, then accepts every write. */
    private static final class Flaky extends OutputStream {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private boolean failed;
        private boolean closed;

        @Override
        public void write(final int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(final byte[] data, final int offset, final int length) throws IOException {
            if (!failed) {
                failed = true;
                throw new IOException("flaky sink");
            }
            bytes.write(data, offset, length);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void testASinkFailureStaysFailedOnceTheSinkRecovers() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var codec : CODECS) {
            final var sink = new Flaky();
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
                    } catch (final IOException error) {
                        failed = true;
                    }
                }
            }
            // Whether the failure came from a write or from the trailer, close reports it.
            assertThrows(IOException.class, output::close, codec.name());
            assertTrue(sink.closed, codec.name());
        }
    }
}
