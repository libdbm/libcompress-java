# libcompress for Java

Pure-Java LZ4, Snappy, GZIP, DEFLATE, Zstandard and Brotli. It needs Java 21,
has no runtime dependencies and uses no `Unsafe`, JNI or native code.

```xml
<dependency>
  <groupId>com.libdbm</groupId>
  <artifactId>libcompress</artifactId>
  <version>1.1.1</version>
</dependency>
```

The module is `com.libdbm.compress`.

## Usage

```java
final var codec = Codecs.create(CodecType.ZSTD);
final byte[] packed = codec.compress(data);

final Result<byte[], ErrorDetails> result = codec.decompress(packed);
if (result.ok()) {
    use(result.value());
} else {
    LOGGER.warn("corrupt page: {}", result.error());
}
```

Each codec has an options record, changed with `with` methods. The defaults are LZ4 frames at level 1 with a content
checksum, raw Snappy, DEFLATE and GZIP at level 6, Zstd at level 3 without a checksum, and Brotli at level 6 with 22
window bits:

```java
final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLevel(9).withChecksum(true));
final var lz4 = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW));
```

For hot paths, take a `Compressor` and a `Decompressor` once and reuse them over your own buffers. Each instance
keeps its tables between calls and must not be shared between threads.

```java
final var compressor = codec.compressor();
final var decompressor = codec.decompressor();

final var output = new byte[codec.bound(length)];
final int size = compressor.compress(input, offset, length, output, 0);

final Result<Integer, ErrorDetails> decoded = decompressor.decompress(output, 0, size, page, 0, page.length);
```

## Parquet codecs

| Parquet `CompressionCodec` | libcompress |
|---|---|
| `UNCOMPRESSED` | `new NoopCodec()` |
| `SNAPPY` | `new SnappyCodec()` (raw format) |
| `GZIP` | `new GZIPCodec()` |
| `LZ4_RAW` | `new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW))` |
| `LZ4` (deprecated) | `new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.HADOOP))` (a page that is not Hadoop-framed decodes as one raw block, as older parquet-cpp wrote it) |
| `ZSTD` | `new ZSTDCodec()` |
| `BROTLI` | `new BrotliCodec()` |
| `LZO` | not supported |

A Parquet reader knows each page's uncompressed size. Pass it: `codec.decompress(page, size)` allocates exactly
that much and fails if the data decodes to any other length.

## Limits and errors

Decoding never trusts sizes declared in the input. The output is capped by the codec's `limit`, 256MB by default
(`Limits.DEFAULT`). Set it per codec with `withLimit`, or for a type with `Codecs.create(type, limit)`. Use
`Limits.UNLIMITED` only for trusted input. A limit of 0 decodes only empty output.

Decoding returns a `Result`. An `Err` carries an `ErrorDetails` whose `kind` is one of:

- `FORMAT`: the input is malformed, truncated or fails a checksum.
- `LIMIT`: the output would exceed the limit, or the capacity of the caller's buffer.
- `UNSUPPORTED`: a valid feature this library does not implement, such as a Zstd dictionary.

Decoders never throw for bad input, and a partial output is never returned as `Ok`, except by a `DeflateCodec` set
`withPartial(true)`: it returns what a truncated stream holds, as `java.util.zip.Inflater` does. Raw DEFLATE ignores
bytes after the final block, as zlib does. Exceptions are kept for programming errors, such as offsets outside an
array.

The `com.libdbm.compress.hash` package exports the `XXH32` and `XXH64` hashes the LZ4 and Zstd frames use.

## Streams

```java
try (var out = codec.output(Files.newOutputStream(path))) {
    out.write(data);
}
try (var in = codec.input(Files.newInputStream(path))) {
    in.transferTo(sink);
}
```

Streams write the format's streaming container: an LZ4 frame, framed Snappy, a GZIP member, a DEFLATE stream, one
Zstd frame or one Brotli stream. Their output does not depend on how the writes are split. LZ4 and Snappy streams need the frame format
(`LZ4Format.FRAME`, the default, and `SnappyFormat.FRAMED`); a block-format codec throws
`UnsupportedOperationException` from `output` and `input`. A failure while reading is a `CompressionException`, an
`IOException` that carries the same `ErrorDetails`. Output already decoded before the failure is returned first.
Readers buffer at most `buffer` compressed bytes (64MB by default). For LZ4 and Zstd, `withVerified(true)` holds
each frame's output until its checksum has been checked.

## Migrating from aircompressor

| aircompressor | libcompress |
|---|---|
| `new ZstdJavaCompressor()` | `new ZSTDCodec().compressor()` |
| `new ZstdJavaDecompressor()` | `new ZSTDCodec().decompressor()` |
| `new Lz4JavaCompressor()` | `new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW)).compressor()` |
| `new SnappyJavaDecompressor()` | `new SnappyCodec().decompressor()` |
| `maxCompressedLength(length)` | `codec.bound(length)` |
| `decompress(...)` returns `int`, throws `MalformedInputException` | `decompress(...)` returns `Result<Integer, ErrorDetails>` |
| `getDecompressedSize(...)` | not needed: `decompress` grows its output up to the limit |

The argument order is the same, except that the compressor takes no output length: size the output with `bound`.
Frames and blocks are standard, so data written by either library decodes with the other.

## Performance

Measured on Apple Silicon with JDK 25, over `byte[]`, as the geometric mean of throughput over 11 inputs against the
pure-Java aircompressor and the JDK's native zlib. Sizes are totals over the 46-file test corpus:

| codec | compress | decompress | size |
|---|---|---|---|
| LZ4 raw, level 1 | 0.86x aircompressor | 0.91x aircompressor | the same |
| Snappy raw | 0.91x aircompressor | 1.70x aircompressor | within 0.2% |
| Zstd level 3 | 0.95x aircompressor | 0.80x aircompressor | 1.3% smaller |
| DEFLATE levels 1, 6, 9 | 0.92-1.30x zlib | 0.70x zlib (level 6) | within 0.05% |

There is no pure-Java Brotli to compare with, so Brotli is measured against this library's GZIP at level 6, the codec
it usually replaces:

| codec | compress | decompress | size |
|---|---|---|---|
| Brotli level 1 | 3.05x GZIP 6 | 1.33x GZIP 6 | 0.8% larger |
| Brotli level 6 | 0.84x GZIP 6 | 1.49x GZIP 6 | 9.5% smaller |
| Brotli level 11 | 0.45x GZIP 6 | 1.53x GZIP 6 | 12.5% smaller |

The inputs include 1MB of zeros and 1MB of a 7-byte period, which Brotli decodes up to 26 times faster than GZIP. On
the text inputs, `world192.txt` and `bible.txt`, Brotli decompresses at 0.44-0.82x GZIP 6.

Reading a stream through `Codec.input` in 8KB reads, at each codec's defaults, in MB of output per second:

| codec | `world192.txt` | `bible.txt` |
|---|---|---|
| LZ4 frame | 1,794 | 1,824 |
| Snappy framed | 1,233 | 1,102 |
| Zstd | 897 | 812 |
| GZIP | 744 | 847 |
| Brotli | 435 | 389 |
| JDK `GZIPInputStream` | 964 | 1,005 |

A call to the LZ4, Snappy, Zstd or DEFLATE codec allocates at most 60 bytes, whatever the input size.

## Building

```
mvn verify                # tests and the javadoc build
mvn verify -Pinterop      # also the lz4, zstd and gzip tools
mvn verify -Pfuzz         # 10^6 mutations per codec
```

The JMH benchmarks under `src/test/java/com/libdbm/compress/benchmarks` compile only in the `bench` profile. JMH's
arguments go in `bench`, and `bench.main` runs one of the size tables instead:

```
mvn -Pbench test-compile exec:exec -Dbench="ZSTDBenchmark -p input=bible.txt"
mvn -Pbench test-compile exec:exec -Dbench.main=com.libdbm.compress.benchmarks.Ratios
mvn -Pbench test-compile exec:exec -Dbench.main=com.libdbm.compress.benchmarks.Sizes
```
