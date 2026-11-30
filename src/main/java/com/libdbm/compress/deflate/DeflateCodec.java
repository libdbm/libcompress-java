package com.libdbm.compress.deflate;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import com.libdbm.compress.Codec;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Result;
import com.libdbm.compress.deflate.internal.Encoder;
import com.libdbm.compress.deflate.internal.Raw;
import com.libdbm.compress.internal.Blocks;

/**
 * Raw DEFLATE (RFC 1951) with no header or trailer, as ZIP entries hold it. Block use only: there are no streams.
 */
public final class DeflateCodec implements Codec {

    private final DeflateOptions options;

    /** A codec with {@link DeflateOptions#defaults()}. */
    public DeflateCodec() {
        this(DeflateOptions.defaults());
    }

    /**
     * A codec with {@code options}.
     *
     * @param options the options
     */
    public DeflateCodec(final DeflateOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * This codec's options.
     *
     * @return the options
     */
    public DeflateOptions options() {
        return options;
    }

    @Override
    public String name() {
        return "DEFLATE";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("Length must not be negative: " + length);
        }
        return Encoder.bound(length);
    }

    @Override
    public Compressor compressor() {
        return new Encoder(options.level());
    }

    @Override
    public Decompressor decompressor() {
        return new Raw(options.limit(), options.partial());
    }

    @Override
    public byte[] compress(final byte[] input) {
        final var output = new byte[bound(input.length)];
        final var count = compressor().compress(input, 0, input.length, output, 0);
        return Arrays.copyOf(output, count);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input) {
        // DEFLATE expands at most 1032:1; start from a few times the input and grow.
        final var hint = (int) Math.min(Math.max(1024, input.length * 4L), Blocks.MAX);
        return Blocks.grow(decompressor(), input, options.limit(), hint);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input, final int size) {
        return Blocks.exact(decompressor(), input, size, options.limit());
    }

    @Override
    public boolean streaming() {
        return false;
    }

    @Override
    public OutputStream output(final OutputStream sink) {
        throw new UnsupportedOperationException("DEFLATE is a block format; use GZIP for streams");
    }

    @Override
    public InputStream input(final InputStream source) {
        throw new UnsupportedOperationException("DEFLATE is a block format; use GZIP for streams");
    }
}
