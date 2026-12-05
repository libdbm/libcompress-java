package com.libdbm.compress.benchmarks;

import io.airlift.compress.v3.lz4.Lz4JavaDecompressor;
import io.airlift.compress.v3.snappy.SnappyJavaDecompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.lz4.LZ4Format;
import com.libdbm.compress.lz4.LZ4Options;
import com.libdbm.compress.snappy.SnappyCodec;
import com.libdbm.compress.support.Pages;
import com.libdbm.compress.zstd.ZSTDCodec;
import org.brotli.dec.BrotliInputStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Decompresses real Apache Parquet pages ({@code <dataset>.<codec>.parquet}) across all five codecs: full sequential
 * file scans, full shuffled-order scans, and individual random page reads, comparing libcompress against aircompressor
 * (Snappy, LZ4 raw, Zstd), JDK {@link GZIPInputStream} (GZIP) and {@code org.brotli:dec} (Brotli).
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class ParquetBenchmark {

    @Param({"dbpedia", "tps"})
    private String dataset;

    @Param({"snappy", "lz4_raw", "zstd", "gzip", "brotli"})
    private String codec;

    private byte[][] pages;
    private int[] sizes;
    private byte[][] shuffled;
    private int[] shuffledSizes;
    private byte[] output;
    private Decompressor ours;
    private Reference reference;
    private int cursor;

    @FunctionalInterface
    private interface Reference {
        int decode(byte[] input, byte[] output, int size);
    }

    @Setup(Level.Trial)
    public void setup() {
        final var root = Path.of(System.getProperty("corpus", "src/test/resources/corpus"));
        final byte[] file;
        try {
            file = Files.readAllBytes(root.resolve("parquet/" + dataset + "." + codec + ".parquet"));
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
        final var list = Pages.read(file);
        final var count = list.size();
        pages = new byte[count][];
        sizes = new int[count];
        var largest = 0;
        for (var i = 0; i < count; i++) {
            final var page = list.get(i);
            pages[i] = page.data();
            sizes[i] = page.size();
            largest = Math.max(largest, page.size());
        }
        final var order = new int[count];
        for (var i = 0; i < count; i++) {
            order[i] = i;
        }
        final var random = new Random(42);
        for (var i = count - 1; i > 0; i--) {
            final var j = random.nextInt(i + 1);
            final var swap = order[i];
            order[i] = order[j];
            order[j] = swap;
        }
        shuffled = new byte[count][];
        shuffledSizes = new int[count];
        for (var i = 0; i < count; i++) {
            shuffled[i] = pages[order[i]];
            shuffledSizes[i] = sizes[order[i]];
        }
        output = new byte[largest];
        ours = decompressor(codec);
        reference = reference(codec);
        cursor = 0;

        final var check = new byte[largest];
        for (var i = 0; i < count; i++) {
            final var result = ours.decompress(pages[i], 0, pages[i].length, output, 0, sizes[i]);
            if (!result.ok() || result.value() != sizes[i]) {
                throw new IllegalStateException("libcompress failed on page " + i + " of " + codec + ": " + result);
            }
            final var expected = reference.decode(pages[i], check, sizes[i]);
            if (expected != sizes[i] || !Arrays.equals(output, 0, sizes[i], check, 0, sizes[i])) {
                throw new IllegalStateException("output mismatch on page " + i + " of " + codec);
            }
        }
    }

    @Benchmark
    public int fullScan() {
        var total = 0;
        for (var i = 0; i < pages.length; i++) {
            total += ours.decompress(pages[i], 0, pages[i].length, output, 0, sizes[i]).value();
        }
        return total;
    }

    @Benchmark
    public int referenceFullScan() {
        var total = 0;
        for (var i = 0; i < pages.length; i++) {
            total += reference.decode(pages[i], output, sizes[i]);
        }
        return total;
    }

    @Benchmark
    public int randomScan() {
        var total = 0;
        for (var i = 0; i < shuffled.length; i++) {
            total += ours.decompress(shuffled[i], 0, shuffled[i].length, output, 0, shuffledSizes[i]).value();
        }
        return total;
    }

    @Benchmark
    public int referenceRandomScan() {
        var total = 0;
        for (var i = 0; i < shuffled.length; i++) {
            total += reference.decode(shuffled[i], output, shuffledSizes[i]);
        }
        return total;
    }

    @Benchmark
    public int randomPage() {
        final var index = cursor;
        cursor = index + 1 == shuffled.length ? 0 : index + 1;
        return ours.decompress(shuffled[index], 0, shuffled[index].length, output, 0, shuffledSizes[index]).value();
    }

    @Benchmark
    public int referenceRandomPage() {
        final var index = cursor;
        cursor = index + 1 == shuffled.length ? 0 : index + 1;
        return reference.decode(shuffled[index], output, shuffledSizes[index]);
    }

    private static Decompressor decompressor(final String codec) {
        return switch (codec) {
            case "snappy" -> new SnappyCodec().decompressor();
            case "lz4_raw" -> new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW)).decompressor();
            case "zstd" -> new ZSTDCodec().decompressor();
            case "gzip" -> new GZIPCodec().decompressor();
            case "brotli" -> new BrotliCodec().decompressor();
            default -> throw new IllegalArgumentException("Unknown codec: " + codec);
        };
    }

    private static Reference reference(final String codec) {
        return switch (codec) {
            case "snappy" -> {
                final var decompressor = new SnappyJavaDecompressor();
                yield (input, out, size) -> decompressor.decompress(input, 0, input.length, out, 0, size);
            }
            case "lz4_raw" -> {
                final var decompressor = new Lz4JavaDecompressor();
                yield (input, out, size) -> decompressor.decompress(input, 0, input.length, out, 0, size);
            }
            case "zstd" -> {
                final var decompressor = new ZstdJavaDecompressor();
                yield (input, out, size) -> decompressor.decompress(input, 0, input.length, out, 0, size);
            }
            case "gzip" -> (input, out, size) -> stream(new ByteArrayInputStream(input), out, size, true);
            case "brotli" -> (input, out, size) -> stream(new ByteArrayInputStream(input), out, size, false);
            default -> throw new IllegalArgumentException("Unknown codec: " + codec);
        };
    }

    private static int stream(final ByteArrayInputStream source, final byte[] out, final int size,
            final boolean gzip) {
        try (InputStream input = gzip ? new GZIPInputStream(source) : new BrotliInputStream(source)) {
            return input.readNBytes(out, 0, size);
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
