package com.libdbm.compress;

import java.io.InputStream;
import java.io.OutputStream;

/**
 * A compression codec with its options. A codec is immutable and thread-safe; its {@link #compress(byte[])} and
 * {@link #decompress(byte[])} methods create a {@link Compressor} or {@link Decompressor} for each call. For many
 * calls, as for the pages of a Parquet file, create one {@link Compressor} or {@link Decompressor} per thread and reuse
 * it.
 *
 * <p>Decoding returns {@link Kind#FORMAT} for malformed input, {@link Kind#LIMIT} when the output would exceed the
 * codec's limit (256MB unless configured otherwise) and {@link Kind#UNSUPPORTED} for input that uses a feature this
 * library does not implement.
 */
public interface Codec {

    /**
     * The codec's name in upper case: {@code "NOOP"}, {@code "SNAPPY"}, {@code "GZIP"}, {@code "DEFLATE"},
     * {@code "LZ4"}, {@code "ZSTD"} or {@code "BROTLI"}.
     *
     * @return the name
     */
    String name();

    /**
     * The largest compressed size of {@code length} input bytes: the output room
     * {@link Compressor#compress(byte[], int, int, byte[], int)} needs.
     *
     * @param length the number of input bytes; not negative
     * @return the largest compressed size
     */
    int bound(int length);

    /**
     * A new compressor that reuses its working state across calls. It is not thread-safe.
     *
     * @return the compressor
     */
    Compressor compressor();

    /**
     * A new decompressor that reuses its working state across calls. It is not thread-safe.
     *
     * @return the decompressor
     */
    Decompressor decompressor();

    /**
     * Compresses {@code input} into a new array.
     *
     * @param input the bytes to compress
     * @return the compressed bytes, which never share storage with {@code input}
     */
    byte[] compress(byte[] input);

    /**
     * Decompresses {@code input} into a new array, bounded by the codec's limit.
     *
     * @param input the compressed bytes
     * @return the decompressed bytes, or the reason they could not be decoded
     */
    Result<byte[], ErrorDetails> decompress(byte[] input);

    /**
     * Decompresses {@code input}, which must decode to exactly {@code size} bytes, as for a Parquet page. Decoding
     * stops once the output would exceed {@code size} ({@link Kind#LIMIT}); a shorter output is a
     * {@link Kind#FORMAT} error.
     *
     * @param input the compressed bytes
     * @param size the expected decompressed size; a negative size is an {@link IllegalArgumentException}
     * @return the {@code size} decompressed bytes, or the reason they could not be decoded
     */
    Result<byte[], ErrorDetails> decompress(byte[] input, int size);

    /**
     * Whether this codec supports {@link #output(OutputStream)} and {@link #input(InputStream)}. Block-only formats
     * (LZ4 raw and Hadoop, Snappy raw, DEFLATE) return {@code false}.
     *
     * @return true if streaming is supported
     */
    boolean streaming();

    /**
     * A stream that compresses what is written to it into {@code sink}, in the codec's framed format. Closing it
     * writes the trailer and closes {@code sink}. History is kept across writes, so the output does not depend on how
     * the writes are split.
     *
     * @param sink where the compressed bytes go
     * @return the compressing stream
     * @throws UnsupportedOperationException for a block-only format (LZ4 raw and Hadoop, Snappy raw, DEFLATE)
     */
    OutputStream output(OutputStream sink);

    /**
     * A stream that decompresses {@code source}, in the codec's framed format, bounded by the codec's limit across
     * all frames. A decode failure is thrown as a {@link CompressionException}. Closing it closes {@code source}.
     *
     * @param source the compressed bytes
     * @return the decompressing stream
     * @throws UnsupportedOperationException for a block-only format (LZ4 raw and Hadoop, Snappy raw, DEFLATE)
     */
    InputStream input(InputStream source);
}
