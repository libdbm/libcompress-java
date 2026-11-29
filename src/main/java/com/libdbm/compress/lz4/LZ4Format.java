package com.libdbm.compress.lz4;

/** The containers an {@link LZ4Codec} reads and writes. */
public enum LZ4Format {
    /** The LZ4 frame format: magic, header, blocks, end mark and optional checksums, as the {@code lz4} tool writes. */
    FRAME,

    /** A single bare LZ4 block with no frame, for containers that record sizes themselves (Parquet {@code LZ4_RAW}). */
    RAW,

    /**
     * Hadoop block framing: outer blocks of a big-endian 32-bit uncompressed length, each followed by inner chunks of a
     * big-endian 32-bit compressed length and a raw block (Parquet's legacy {@code LZ4}).
     */
    HADOOP
}
