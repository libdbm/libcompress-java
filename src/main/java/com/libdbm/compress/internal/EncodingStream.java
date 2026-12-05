package com.libdbm.compress.internal;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/**
 * The compressing {@link OutputStream} every framed codec returns from {@code Codec.output}: the header is written
 * before the first output, each write goes to {@link #encode(byte[], int, int)}, and closing writes the trailer
 * through {@link #finish()} and closes the sink. There is no block flush: {@link #flush()} flushes the sink only.
 * A sink failure is kept: later writes and {@link #close()} throw it, since what reached the sink is incomplete.
 */
public abstract class EncodingStream extends OutputStream {

    /** Where the compressed bytes go. */
    protected final OutputStream sink;

    private final byte[] single = new byte[1];
    private boolean started;
    private boolean closed;
    private IOException failure;

    /**
     * A stream writing to {@code sink}.
     *
     * @param sink where the compressed bytes go
     */
    protected EncodingStream(final OutputStream sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    @Override
    public final void write(final int value) throws IOException {
        single[0] = (byte) value;
        write(single, 0, 1);
    }

    @Override
    public final void write(final byte[] bytes, final int offset, final int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (closed) {
            throw new IOException("Stream closed");
        }
        if (failure != null) {
            throw failure;
        }
        try {
            start();
            if (length > 0) {
                encode(bytes, offset, length);
            }
        } catch (final IOException error) {
            failure = error;
            throw error;
        } catch (final RuntimeException error) {
            // An unchecked failure leaves the sink as incomplete as a checked one does.
            failure = new IOException(error);
            throw error;
        }
    }

    @Override
    public final void flush() throws IOException {
        sink.flush();
    }

    @Override
    public final void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try (sink) {
            if (failure != null) {
                throw failure;
            }
            start();
            finish();
        }
    }

    private void start() throws IOException {
        if (!started) {
            started = true;
            header();
        }
    }

    /**
     * Writes the frame or member header to {@link #sink}.
     *
     * @throws IOException if the sink fails
     */
    protected abstract void header() throws IOException;

    /**
     * Compresses {@code bytes[offset, offset + length)}, writing whatever blocks fill to {@link #sink}.
     *
     * @param bytes the input
     * @param offset the first byte
     * @param length the number of bytes, positive
     * @throws IOException if the sink fails
     */
    protected abstract void encode(byte[] bytes, int offset, int length) throws IOException;

    /**
     * Compresses what is buffered and writes the trailer to {@link #sink}.
     *
     * @throws IOException if the sink fails
     */
    protected abstract void finish() throws IOException;
}
