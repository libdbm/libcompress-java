/**
 * Pure-Java LZ4, Snappy, GZIP, DEFLATE, Zstd and Brotli compression.
 * Expected decode failures are returned as {@link com.libdbm.compress.Result}s; only programming errors throw.
 */
module com.libdbm.compress {
    exports com.libdbm.compress;
    exports com.libdbm.compress.brotli;
    exports com.libdbm.compress.deflate;
    exports com.libdbm.compress.hash;
    exports com.libdbm.compress.lz4;
    exports com.libdbm.compress.noop;
    exports com.libdbm.compress.snappy;
    exports com.libdbm.compress.zstd;
}
