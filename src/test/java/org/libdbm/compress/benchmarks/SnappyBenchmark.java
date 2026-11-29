package org.libdbm.compress.benchmarks;

import io.airlift.compress.v3.snappy.SnappyJavaCompressor;
import io.airlift.compress.v3.snappy.SnappyJavaDecompressor;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.libdbm.compress.Compressor;
import org.libdbm.compress.Decompressor;
import org.libdbm.compress.snappy.SnappyCodec;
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
 * Snappy raw blocks: libcompress against aircompressor. Each side decodes aircompressor's block, so the decoders do
 * the same work. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class SnappyBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] original;
    private byte[] block;
    private byte[] compressed;
    private byte[] output;
    private Compressor ours;
    private Decompressor restorer;
    private SnappyJavaCompressor air;
    private SnappyJavaDecompressor unair;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        final var codec = new SnappyCodec();
        air = new SnappyJavaCompressor();
        unair = new SnappyJavaDecompressor();
        compressed = new byte[Math.max(codec.bound(original.length), air.maxCompressedLength(original.length))];
        final var size = air.compress(original, 0, original.length, compressed, 0, compressed.length);
        block = Arrays.copyOf(compressed, size);
        output = new byte[original.length];
        ours = codec.compressor();
        restorer = codec.decompressor();
    }

    @Benchmark
    public int oursCompress() {
        return ours.compress(original, 0, original.length, compressed, 0);
    }

    @Benchmark
    public int aircompressorCompress() {
        return air.compress(original, 0, original.length, compressed, 0, compressed.length);
    }

    @Benchmark
    public int oursDecompress() {
        return restorer.decompress(block, 0, block.length, output, 0, output.length).value();
    }

    @Benchmark
    public int aircompressorDecompress() {
        return unair.decompress(block, 0, block.length, output, 0, output.length);
    }
}
