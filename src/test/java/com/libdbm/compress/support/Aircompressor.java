package com.libdbm.compress.support;

import io.airlift.compress.v3.Compressor;
import io.airlift.compress.v3.Decompressor;
import io.airlift.compress.v3.lz4.Lz4JavaCompressor;
import io.airlift.compress.v3.lz4.Lz4JavaDecompressor;
import io.airlift.compress.v3.snappy.SnappyJavaCompressor;
import io.airlift.compress.v3.snappy.SnappyJavaDecompressor;
import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import java.util.Arrays;

/**
 * aircompressor's Java codecs as an oracle: its LZ4 raw, Snappy raw and Zstd output must decode with ours,
 * and ours with it.
 */
public enum Aircompressor {
    /** LZ4 raw blocks. */
    LZ4,
    /** Snappy raw blocks. */
    SNAPPY,
    /** Zstd frames. */
    ZSTD;

    private Compressor compressor() {
        return switch (this) {
            case LZ4 -> new Lz4JavaCompressor();
            case SNAPPY -> new SnappyJavaCompressor();
            case ZSTD -> new ZstdJavaCompressor();
        };
    }

    private Decompressor decompressor() {
        return switch (this) {
            case LZ4 -> new Lz4JavaDecompressor();
            case SNAPPY -> new SnappyJavaDecompressor();
            case ZSTD -> new ZstdJavaDecompressor();
        };
    }

    /**
     * Compresses {@code input} with aircompressor.
     *
     * @param input the bytes to compress
     * @return the compressed bytes
     */
    public byte[] compress(final byte[] input) {
        final var compressor = compressor();
        final var output = new byte[compressor.maxCompressedLength(input.length)];
        final var size = compressor.compress(input, 0, input.length, output, 0, output.length);
        return Arrays.copyOf(output, size);
    }

    /**
     * Decompresses {@code input}, which decodes to {@code size} bytes, with aircompressor.
     *
     * @param input the compressed bytes
     * @param size the decompressed size
     * @return the decompressed bytes
     */
    public byte[] decompress(final byte[] input, final int size) {
        final var output = new byte[size];
        final var count = decompressor().decompress(input, 0, input.length, output, 0, size);
        return Arrays.copyOf(output, count);
    }
}
