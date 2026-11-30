package com.libdbm.compress.noop;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import com.libdbm.compress.Codec;
import com.libdbm.compress.CompressionException;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.Result;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;

/**
 * The pass-through codec: data is copied unchanged. For tests, benchmarks and Parquet's {@code UNCOMPRESSED} codec.
 * Like every codec it enforces its limit on decompression.
 */
public final class NoopCodec implements Codec {

    private final long limit;

    /** A pass-through codec with the default limit of {@link Limits#DEFAULT}. */
    public NoopCodec() {
        this(Limits.DEFAULT);
    }

    /**
     * A pass-through codec whose decoding is capped at {@code limit} bytes.
     *
     * @param limit the decode limit in bytes, not negative (0 decodes only empty output); {@link Limits#UNLIMITED}
     *     for trusted input only
     */
    public NoopCodec(final long limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("Limit must not be negative: " + limit);
        }
        this.limit = limit;
    }

    @Override
    public String name() {
        return "NOOP";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("Length must not be negative: " + length);
        }
        return length;
    }

    @Override
    public Compressor compressor() {
        return new Copier();
    }

    @Override
    public Decompressor decompressor() {
        return new Restorer(limit);
    }

    @Override
    public byte[] compress(final byte[] input) {
        return input.clone();
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input) {
        if (input.length > limit) {
            return Result.fail(Kind.LIMIT, Malformed.limit(limit).getMessage());
        }
        return Result.ok(input.clone());
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input, final int size) {
        return Blocks.exact(decompressor(), input, size, limit);
    }

    @Override
    public boolean streaming() {
        return true;
    }

    @Override
    public OutputStream output(final OutputStream sink) {
        return new FilterOutputStream(sink) {
            private boolean closed;

            @Override
            public void write(final int value) throws IOException {
                check();
                out.write(value);
            }

            @Override
            public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                check();
                out.write(bytes, offset, length);
            }

            @Override
            public void close() throws IOException {
                closed = true;
                super.close();
            }

            private void check() throws IOException {
                if (closed) {
                    throw new IOException("Stream closed");
                }
            }
        };
    }

    @Override
    public InputStream input(final InputStream source) {
        return new Bounded(source, limit);
    }

    /**
     * Passes {@code source} through, failing once more than {@code limit} bytes have been read and staying failed, and
     * rejecting reads once closed. Mark and reset are not supported, since a reset would count the same bytes twice.
     */
    private static final class Bounded extends FilterInputStream {

        private final long limit;
        private long total;
        private boolean closed;
        private CompressionException failure;

        Bounded(final InputStream source, final long limit) {
            super(source);
            this.limit = limit;
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        @Override
        public void mark(final int limit) {
        }

        @Override
        public void reset() throws IOException {
            throw new IOException("Mark and reset are not supported");
        }

        @Override
        public int read() throws IOException {
            check();
            final var value = in.read();
            if (value >= 0) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int length) throws IOException {
            check();
            final var count = in.read(bytes, offset, length);
            if (count > 0) {
                count(count);
            }
            return count;
        }

        @Override
        public long skip(final long count) throws IOException {
            check();
            final var skipped = in.skip(count);
            if (skipped <= 0) {
                // A negative count from a broken source skipped nothing.
                return 0;
            }
            count(skipped);
            return skipped;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            super.close();
        }

        private void check() throws IOException {
            if (closed) {
                throw new IOException("Stream closed");
            }
            if (failure != null) {
                throw failure;
            }
        }

        private void count(final long count) throws CompressionException {
            if (count > limit - total) {
                failure = new CompressionException(
                        new ErrorDetails(Kind.LIMIT, Malformed.limit(limit).getMessage()));
                throw failure;
            }
            total += count;
        }
    }

    private static final class Copier implements Compressor {

        @Override
        public int compress(final byte[] input, final int offset, final int length, final byte[] output,
                final int position) {
            Objects.checkFromIndexSize(offset, length, input.length);
            Objects.checkFromIndexSize(position, length, output.length);
            System.arraycopy(input, offset, output, position, length);
            return length;
        }
    }

    private static final class Restorer extends BlockDecompressor {

        Restorer(final long limit) {
            super(limit);
        }

        @Override
        protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position, final int capacity) {
            if (length > capacity) {
                throw Malformed.limit(capacity);
            }
            System.arraycopy(input, offset, output, position, length);
            return length;
        }
    }
}
