package com.libdbm.compress.benchmarks;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.lz4.LZ4Codec;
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
 * LZ4 frames written by libcompress at the default level and block size: decoding into a buffer of the right size
 * against {@code codec.decompress(byte[])}, which sizes the output itself. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class LZ4FrameBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] frame;
    private byte[] output;
    private LZ4Codec codec;
    private Decompressor decompressor;

    @Setup(Level.Trial)
    public void setup() {
        final var original = Inputs.load(input);
        codec = new LZ4Codec();
        frame = codec.compress(original);
        output = new byte[original.length];
        decompressor = codec.decompressor();
        if (!Arrays.equals(codec.decompress(frame).value(), original)) {
            throw new IllegalStateException("libcompress does not decode " + input);
        }
    }

    @Benchmark
    public int decompress() {
        return decompressor.decompress(frame, 0, frame.length, output, 0, output.length).value();
    }

    @Benchmark
    public int oneShot() {
        return codec.decompress(frame).value().length;
    }
}
