package com.libdbm.compress.benchmarks;

import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import io.airlift.compress.v3.zstd.ZstdJavaDecompressor;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.zstd.ZSTDCodec;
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
 * Zstd at level 3: libcompress against aircompressor, whose Java compressor has only its default level (3). Both
 * decoders decode aircompressor's frame. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class ZSTDBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] original;
    private byte[] frame;
    private byte[] compressed;
    private byte[] output;
    private ZSTDCodec codec;
    private Compressor ours;
    private Decompressor restorer;
    private ZstdJavaCompressor air;
    private ZstdJavaDecompressor unair;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        codec = new ZSTDCodec();
        air = new ZstdJavaCompressor();
        unair = new ZstdJavaDecompressor();
        compressed = new byte[Math.max(codec.bound(original.length), air.maxCompressedLength(original.length))];
        frame = Arrays.copyOf(compressed, air.compress(original, 0, original.length, compressed, 0,
                compressed.length));
        output = new byte[original.length];
        ours = codec.compressor();
        restorer = codec.decompressor();
        if (!Arrays.equals(codec.decompress(frame).value(), original)) {
            throw new IllegalStateException("libcompress does not decode " + input);
        }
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
        return restorer.decompress(frame, 0, frame.length, output, 0, output.length).value();
    }

    @Benchmark
    public int oneShot() {
        return codec.decompress(frame).value().length;
    }

    @Benchmark
    public int aircompressorDecompress() {
        return unair.decompress(frame, 0, frame.length, output, 0, output.length);
    }
}
