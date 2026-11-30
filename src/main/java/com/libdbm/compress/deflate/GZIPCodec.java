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
import com.libdbm.compress.deflate.internal.Member;
import com.libdbm.compress.deflate.internal.Streams;
import com.libdbm.compress.internal.Blocks;

/**
 * GZIP (RFC 1952): DEFLATE with a header and a CRC32 and size trailer, as the {@code gzip} tool reads and writes it.
 * Concatenated members decode into one output.
 */
public final class GZIPCodec implements Codec {

    private final GZIPOptions options;
    private final byte[] header;

    /** A codec with {@link GZIPOptions#defaults()}. */
    public GZIPCodec() {
        this(GZIPOptions.defaults());
    }

    /**
     * A codec with {@code options}.
     *
     * @param options the options
     */
    public GZIPCodec(final GZIPOptions options) {
        this.options = Objects.requireNonNull(options, "options");
        this.header = Member.header(options.level(), options.mtime(), options.filename(), options.comment());
    }

    /**
     * This codec's options.
     *
     * @return the options
     */
    public GZIPOptions options() {
        return options;
    }

    @Override
    public String name() {
        return "GZIP";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("Length must not be negative: " + length);
        }
        return Member.bound(header.length, length);
    }

    @Override
    public Compressor compressor() {
        return new Member.Writer(options.level(), options.mtime(), options.filename(), options.comment());
    }

    @Override
    public Decompressor decompressor() {
        return new Member.Reader(options.limit());
    }

    @Override
    public byte[] compress(final byte[] input) {
        final var output = new byte[bound(input.length)];
        final var count = compressor().compress(input, 0, input.length, output, 0);
        return Arrays.copyOf(output, count);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input) {
        return Blocks.grow(decompressor(), input, options.limit(), Member.hint(input));
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input, final int size) {
        return Blocks.exact(decompressor(), input, size, options.limit());
    }

    @Override
    public boolean streaming() {
        return true;
    }

    @Override
    public OutputStream output(final OutputStream sink) {
        // A copy: the writer hands it to the sink, which may change it.
        return new Streams.Writer(sink, options.level(), header.clone());
    }

    @Override
    public InputStream input(final InputStream source) {
        return new Streams.Reader(source, options.limit(), options.buffer(), options.verified());
    }
}
