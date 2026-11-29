package org.libdbm.compress.brotli;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import org.libdbm.compress.Codec;
import org.libdbm.compress.Compressor;
import org.libdbm.compress.Decompressor;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Result;
import org.libdbm.compress.brotli.internal.Decoder;
import org.libdbm.compress.brotli.internal.Encoder;
import org.libdbm.compress.brotli.internal.Streams;
import org.libdbm.compress.internal.Blocks;

/**
 * Brotli (RFC 7932), as the {@code brotli} tool reads it and as Parquet {@code BROTLI} pages hold it. The decoder
 * handles the whole format: block switching, context modeling, the static dictionary and its 121 transforms, and
 * windows to 16MB. The large-window extension is {@link org.libdbm.compress.Kind#UNSUPPORTED}. Shared dictionaries
 * (RFC 9842) are not implemented, and nothing in a stream marks one: such a stream fails as
 * {@link org.libdbm.compress.Kind#FORMAT}, or can decode to wrong bytes. Brotli has no checksum, so a corrupt stream
 * can decode to wrong bytes; bytes after the end of a stream are an error.
 *
 * <p>The encoder writes meta-blocks of 256KB with one block type per category, found by a hash-chain match finder
 * (greedy at levels 1-3, lazy above), and stores a meta-block when that is smaller. Matches reach back at most 1MB,
 * so a stream declares a window of at most {@code WBITS} 20 whatever larger window is configured. The stream
 * writer produces the same bytes as {@link #compress(byte[])} however the writes are split.
 */
public final class BrotliCodec implements Codec {

    private final BrotliOptions options;

    /** A codec with {@link BrotliOptions#defaults()}. */
    public BrotliCodec() {
        this(BrotliOptions.defaults());
    }

    /**
     * A codec with {@code options}.
     *
     * @param options the options
     */
    public BrotliCodec(final BrotliOptions options) {
        this.options = Objects.requireNonNull(options, "options");
    }

    /**
     * This codec's options.
     *
     * @return the options
     */
    public BrotliOptions options() {
        return options;
    }

    @Override
    public String name() {
        return "BROTLI";
    }

    @Override
    public int bound(final int length) {
        if (length < 0) {
            throw new IllegalArgumentException("length must not be negative: " + length);
        }
        return Encoder.bound(length);
    }

    @Override
    public Compressor compressor() {
        return new Encoder(options.level(), options.window());
    }

    @Override
    public Decompressor decompressor() {
        return new Decoder(options.limit());
    }

    @Override
    public byte[] compress(final byte[] input) {
        final var output = new byte[bound(input.length)];
        final var count = compressor().compress(input, 0, input.length, output, 0);
        return Arrays.copyOf(output, count);
    }

    @Override
    public Result<byte[], ErrorDetails> decompress(final byte[] input) {
        return Blocks.grow(decompressor(), input, options.limit(), Decoder.hint(input));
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
        return new Streams.Writer(sink, options.level(), options.window());
    }

    @Override
    public InputStream input(final InputStream source) {
        return new Streams.Reader(source, options.limit(), options.buffer());
    }
}
