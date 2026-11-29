package org.libdbm.compress.benchmarks;

import io.airlift.compress.v3.lz4.Lz4JavaCompressor;
import java.util.concurrent.TimeUnit;
import org.libdbm.compress.Compressor;
import org.libdbm.compress.lz4.LZ4Codec;
import org.libdbm.compress.lz4.LZ4Format;
import org.libdbm.compress.lz4.LZ4Options;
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
 * LZ4 level 1 raw encoding: libcompress against aircompressor. Both run the reference LZ4 loop, which skips ahead
 * after misses. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class LZ4EncodeBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] original;
    private byte[] output;
    private Compressor ours;
    private Lz4JavaCompressor air;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        air = new Lz4JavaCompressor();
        final var codec = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW));
        final var room = Math.max(codec.bound(original.length), air.maxCompressedLength(original.length));
        output = new byte[room];
        ours = codec.compressor();
    }

    @Benchmark
    public int ours() {
        return ours.compress(original, 0, original.length, output, 0);
    }

    @Benchmark
    public int aircompressor() {
        return air.compress(original, 0, original.length, output, 0, output.length);
    }
}
