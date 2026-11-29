# Changelog

## 1.0.0 - 2026-11-29

First release, for Java 21, with no runtime dependencies and no `Unsafe`, JNI or native code.

- Codecs: LZ4 (frame, raw block and Hadoop formats, levels 1-9), Snappy (raw and framed), DEFLATE and GZIP
  (levels 1-9, concatenated GZIP members), Zstandard (levels 1-22, concatenated and skippable frames), Brotli
  (levels 1-11, windows 10-24) and a pass-through codec: every format Parquet uses except LZO. The Brotli decoder
  reads the whole format, including block switching, context modeling and the static dictionary.
- API: `Codec` for whole arrays and streams, reusable `Compressor` and `Decompressor` instances over caller arrays,
  `Codecs.create` by `CodecType`, and options records (defaults: LZ4 frames at level 1, raw Snappy, DEFLATE and GZIP
  at level 6, Zstandard at level 3, Brotli at level 6). There are no `MemorySegment` or `ByteBuffer` overloads:
  callers with off-heap data copy it into an array.
- Decoding returns `Result<T, ErrorDetails>` with a `Kind` of `FORMAT`, `LIMIT` or `UNSUPPORTED`, never trusts sizes
  declared in the input, and caps output at a per-codec limit (256MB by default).
- Streams: a failed source or sink stays failed, so later reads, writes and `close` throw the same error; bytes
  decoded before a decode failure are returned first. A closed stream rejects reads and writes.
- Output decodes with the reference `lz4`, `zstd`, `gzip` and `brotli` tools and with aircompressor.
- Encoders: Zstandard uses repeat offsets, a double-fast search at levels 1-3, lazy matching, entropy tables chosen
  by cost, and hash chains that reach across the window from level 4. LZ4 level 1 is the reference LZ4 fast loop.
  Brotli streams declare a window no larger than the 1MB their matches reach.

Not included: Zstd dictionaries, the Brotli large-window extension and shared dictionaries, LZO, and Hadoop or
parquet-java adapters.
