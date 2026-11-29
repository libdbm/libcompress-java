package org.libdbm.compress.zstd;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import org.libdbm.compress.Codec;
import org.libdbm.compress.Compressor;
import org.libdbm.compress.Decompressor;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Result;
import org.libdbm.compress.internal.Blocks;
import org.libdbm.compress.zstd.internal.Frame;
import org.libdbm.compress.zstd.internal.FrameWriter;
import org.libdbm.compress.zstd.internal.Streams;

/** Zstandard (RFC 8878) without dictionaries, as the {@code zstd} tool reads and writes it. */
public final class ZSTDCodec implements Codec {

    private final ZSTDOptions options;

    /** A codec with {@link ZSTDOptions#defaults()}. */
    public ZSTDCodec() {
        this(ZSTDOptions.defaults());
    }

    /**
     * A codec with {@code options}.
     *
     * @param options the options
     */
    public ZSTDCodec(final ZSTDOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * This codec's options.
     *
     * @return the options
     */
    public ZSTDOptions options() {
        return options;
    }

    @Override
    public String name() {
        return "ZSTD";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("length must not be negative: " + length);
        }
        return FrameWriter.bound(length, options.block());
    }

    @Override
    public Compressor compressor() {
        return new FrameWriter(options.level(), options.block(), options.checksum(), options.validate(),
                options.strict());
    }

    @Override
    public Decompressor decompressor() {
        return new Frame.Reader(options.limit(), options.window());
    }

    @Override
    public byte[] compress(final byte[] input) {
        final var output = new byte[bound(input.length)];
        final var count = compressor().compress(input, 0, input.length, output, 0);
        return Arrays.copyOf(output, count);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input) {
        return Blocks.grow(decompressor(), input, options.limit(), Frame.hint(input));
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
        return new Streams.Writer(sink, options.level(), options.block(), options.checksum(), options.validate(),
                options.strict());
    }

    @Override
    public InputStream input(final InputStream source) {
        return new Streams.Reader(source, options.limit(), options.buffer(), options.verified(), options.window());
    }
}
