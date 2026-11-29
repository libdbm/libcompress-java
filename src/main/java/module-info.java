/**
 * Pure-Java LZ4, Snappy, GZIP, DEFLATE, Zstd and Brotli compression.
 * Expected decode failures are returned as {@link org.libdbm.compress.Result}s; only programming errors throw.
 */
module org.libdbm.compress {
    exports org.libdbm.compress;
    exports org.libdbm.compress.brotli;
    exports org.libdbm.compress.deflate;
    exports org.libdbm.compress.lz4;
    exports org.libdbm.compress.noop;
    exports org.libdbm.compress.snappy;
    exports org.libdbm.compress.zstd;
}
