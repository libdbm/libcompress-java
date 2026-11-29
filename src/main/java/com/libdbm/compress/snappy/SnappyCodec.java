package com.libdbm.compress.snappy;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import com.libdbm.compress.Codec;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Result;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.snappy.internal.Decoder;
import com.libdbm.compress.snappy.internal.Encoder;
import com.libdbm.compress.snappy.internal.Framed;
import com.libdbm.compress.snappy.internal.Streams;

/** Snappy in the raw-block (Parquet {@code SNAPPY}) or framing format. */
public final class SnappyCodec implements Codec {

    private final SnappyOptions options;

    /** A codec with {@link SnappyOptions#defaults()}. */
    public SnappyCodec() {
        this(SnappyOptions.defaults());
    }

    /**
     * A codec with {@code options}.
     *
     * @param options the options
     */
    public SnappyCodec(final SnappyOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * This codec's options.
     *
     * @return the options
     */
    public SnappyOptions options() {
        return options;
    }

    @Override
    public String name() {
        return "SNAPPY";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("length must not be negative: " + length);
        }
        return switch (options.format()) {
            case RAW -> Encoder.bound(length);
            case FRAMED -> Framed.bound(length, options.chunk());
        };
    }

    @Override
    public Compressor compressor() {
        return switch (options.format()) {
            case RAW -> new Encoder();
            case FRAMED -> new Framed.Writer(options.chunk());
        };
    }

    @Override
    public Decompressor decompressor() {
        return switch (options.format()) {
            case RAW -> new Decoder(options.limit());
            case FRAMED -> new Framed.Reader(options.limit());
        };
    }

    @Override
    public byte[] compress(final byte[] input) {
        final var output = new byte[bound(input.length)];
        final var count = compressor().compress(input, 0, input.length, output, 0);
        return Arrays.copyOf(output, count);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input) {
        final var hint = options.format() == SnappyFormat.RAW ? Decoder.hint(input)
                : (int) Math.min(Math.max(1024, input.length * 4L), Blocks.MAX);
        return Blocks.grow(decompressor(), input, options.limit(), hint);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input, final int size) {
        return Blocks.exact(decompressor(), input, size, options.limit());
    }

    @Override
    public boolean streaming() {
        return options.format() == SnappyFormat.FRAMED;
    }

    @Override
    public OutputStream output(final OutputStream sink) {
        framed();
        return new Streams.Writer(sink, options.chunk());
    }

    @Override
    public InputStream input(final InputStream source) {
        framed();
        return new Streams.Reader(source, options.limit(), options.buffer());
    }

    private void framed() {
        if (options.format() != SnappyFormat.FRAMED) {
            throw new UnsupportedOperationException("Snappy raw is a block format");
        }
    }
}
