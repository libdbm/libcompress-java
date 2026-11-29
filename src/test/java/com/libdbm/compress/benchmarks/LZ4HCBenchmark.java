package com.libdbm.compress.benchmarks;

import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.lz4.LZ4Options;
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
 * LZ4 frames at level 9. There is no aircompressor comparison, as aircompressor has no high-compression encoder.
 * Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class LZ4HCBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] original;
    private byte[] frame;
    private byte[] compressed;
    private byte[] output;
    private Compressor ours;
    private Decompressor restorer;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        final var codec = new LZ4Codec(LZ4Options.defaults().withLevel(9));
        compressed = new byte[codec.bound(original.length)];
        frame = codec.compress(original);
        output = new byte[original.length];
        ours = codec.compressor();
        restorer = codec.decompressor();
    }

    @Benchmark
    public int oursCompress() {
        return ours.compress(original, 0, original.length, compressed, 0);
    }

    @Benchmark
    public int oursDecompress() {
        return restorer.decompress(frame, 0, frame.length, output, 0, output.length).value();
    }
}
