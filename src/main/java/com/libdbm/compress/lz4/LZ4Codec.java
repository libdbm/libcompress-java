package com.libdbm.compress.lz4;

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
import com.libdbm.compress.lz4.internal.Decoder;
import com.libdbm.compress.lz4.internal.Encoder;
import com.libdbm.compress.lz4.internal.Frame;
import com.libdbm.compress.lz4.internal.Hadoop;
import com.libdbm.compress.lz4.internal.Streams;

/**
 * LZ4 in the frame, raw-block (Parquet {@code LZ4_RAW}) or Hadoop (Parquet {@code LZ4}) format. Level 1 is the fast
 * encoder, 2-9 high-compression mode.
 */
public final class LZ4Codec implements Codec {

    private final LZ4Options options;

    /** A codec with {@link LZ4Options#defaults()}. */
    public LZ4Codec() {
        this(LZ4Options.defaults());
    }

    /**
     * A codec with {@code options}.
     *
     * @param options the options
     */
    public LZ4Codec(final LZ4Options options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * This codec's options.
     *
     * @return the options
     */
    public LZ4Options options() {
        return options;
    }

    @Override
    public String name() {
        return "LZ4";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("Length must not be negative: " + length);
        }
        return switch (options.format()) {
            case RAW -> Encoder.bound(length);
            case HADOOP -> Hadoop.bound(length);
            case FRAME -> Frame.bound(length, options.block());
        };
    }

    @Override
    public Compressor compressor() {
        return switch (options.format()) {
            case RAW -> new Encoder(options.level());
            case HADOOP -> new Hadoop.Writer(options.level());
            case FRAME -> new Frame.Writer(options.block(), options.checksum(), options.level());
        };
    }

    @Override
    public Decompressor decompressor() {
        return switch (options.format()) {
            case RAW -> new Decoder(options.limit());
            case HADOOP -> new Hadoop.Reader(options.limit());
            case FRAME -> new Frame.Reader(options.limit());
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
        // The declared content size of a frame, the outer block lengths of Hadoop framing, or a few times a raw block,
        // growing as needed.
        final var hint = switch (options.format()) {
            case FRAME -> Frame.hint(input);
            case HADOOP -> Hadoop.hint(input);
            case RAW -> (int) Math.min(input.length * 3L + 64, Blocks.MAX);
        };
        return Blocks.grow(decompressor(), input, options.limit(), hint);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input, final int size) {
        return Blocks.exact(decompressor(), input, size, options.limit());
    }

    @Override
    public boolean streaming() {
        return options.format() == LZ4Format.FRAME;
    }

    @Override
    public OutputStream output(final OutputStream sink) {
        framed();
        return new Streams.Writer(sink, options.level(), options.checksum(), options.block());
    }

    @Override
    public InputStream input(final InputStream source) {
        framed();
        return new Streams.Reader(source, options.limit(), options.buffer(), options.verified());
    }

    private void framed() {
        if (options.format() != LZ4Format.FRAME) {
            throw new UnsupportedOperationException("LZ4 " + options.format() + " is a block format");
        }
    }
}
