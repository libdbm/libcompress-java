# Changelog

## 1.1.1 - 2026-12-05

Faster decoding, with no change to the public API, the error model or decoded output.

- LZ4 frames declare their content size (FLG bit `0x08`), so a one-shot decode sizes its output once. The field is
  optional in the LZ4 frame format and read by every conforming decoder, including the `lz4` tool. Empty input
  still writes no size, as the reference encoder does. `Frame.bound` grows by 8 bytes.
- Decoders: ZSTD sequence tables are packed into one `long` per state (about 7% faster on text); DEFLATE and GZIP
  keep the bit state in locals and use power-of-two Huffman tables (4 to 6%); LZ4 copies the tail of a long
  overlapping match 8 bytes at a time; Brotli, Snappy and LZ4 decode loops are rewritten, and all decoders share one
  match copy that doubles its `arraycopy` for long overlaps.
- `BrotliCodec.decompress(byte[])` grows its output between meta-blocks instead of restarting the decode.
- The GZIP stream reader hands out the inflater's window instead of copying each block.
- `XXH32` and `XXH64` `update` are 13% to 54% faster.
- An encoding stream whose sink throws an unchecked exception stays failed, as it does for an `IOException`.

## 1.1.0 - 2026-11-30

- Messages start with a capital letter, as in "Decompressed size exceeds the limit of 600 bytes".
- `decompress(input, size)` reports output past `size` as "Decompressed size exceeds the limit of N bytes", naming
  the bound it stopped at, as the codec's limit does.
- A decode limit of 0 is accepted and decodes only empty output; a negative limit is still an argument error.
- LZ4 `HADOOP` decodes input that fails as Hadoop framing again as one raw block, as older parquet-cpp wrote
  Parquet's `LZ4` pages. A block's declared size is checked against the limit only once its first chunk fits the
  input, so input that is not Hadoop framing fails as `FORMAT`, not `LIMIT`.
- `DeflateCodec` ignores bytes after the final block, as zlib and `java.util.zip.Inflater` do.
- `DeflateOptions.withPartial(true)` returns what a truncated DEFLATE stream holds instead of failing, as
  `java.util.zip.Inflater` does; corrupt data is still a `FORMAT` error. `DeflateOptions` gains a third component,
  `partial`, so a record pattern written against 1.0.0 (`DeflateOptions(var level, var limit)`) no longer compiles;
  the two-argument constructor remains.
- `XXH32` and `XXH64` are exported in `com.libdbm.compress.hash`; `hash` and `update` reject a range outside the
  array with `IndexOutOfBoundsException`.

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
