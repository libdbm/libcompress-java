package org.libdbm.compress.snappy;

/** The containers a {@link SnappyCodec} reads and writes. */
public enum SnappyFormat {
    /** A raw block with a varint length prefix (Parquet {@code SNAPPY}). */
    RAW,

    /** The Snappy framing format, with CRC32C chunk checksums, as {@code snzip} writes it. */
    FRAMED
}
