package com.libdbm.compress.support;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import com.libdbm.compress.Codec;

/** Stream helpers for the codec tests. */
public final class Streaming {

    private Streaming() {
    }

    /**
     * {@code chunks} written in order to the codec's output stream.
     *
     * @param codec the codec
     * @param chunks the writes
     * @return the compressed bytes
     */
    public static byte[] compress(final Codec codec, final List<byte[]> chunks) {
        final var sink = new ByteArrayOutputStream();
        try (var output = codec.output(sink)) {
            for (final var chunk : chunks) {
                output.write(chunk);
            }
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
        return sink.toByteArray();
    }

    /**
     * {@code data} split into writes of {@code size} bytes.
     *
     * @param data the bytes
     * @param size the write size
     * @return the writes
     */
    public static List<byte[]> split(final byte[] data, final int size) {
        final var chunks = new ArrayList<byte[]>();
        for (var i = 0; i < data.length; i += size) {
            chunks.add(Arrays.copyOfRange(data, i, Math.min(data.length, i + size)));
        }
        return chunks;
    }

    /**
     * {@code compressed} decoded through the codec's input stream, its source returning at most {@code size} bytes
     * per read.
     *
     * @param codec the codec
     * @param compressed the compressed bytes
     * @param size the most bytes the source returns per read
     * @return the decoded bytes
     * @throws IOException for a decode failure, as a {@code CompressionException}
     */
    public static byte[] decompress(final Codec codec, final byte[] compressed, final int size) throws IOException {
        try (var input = codec.input(trickle(new ByteArrayInputStream(compressed), size))) {
            return input.readAllBytes();
        }
    }

    /**
     * {@code source} returning at most {@code size} bytes per read.
     *
     * @param source the stream
     * @param size the most bytes per read
     * @return the throttled stream
     */
    private static InputStream trickle(final InputStream source, final int size) {
        return new FilterInputStream(source) {
            @Override
            public int read(final byte[] bytes, final int offset, final int length) throws IOException {
                return in.read(bytes, offset, Math.min(length, size));
            }
        };
    }
}
