package com.libdbm.compress.benchmarks;

import io.airlift.compress.v3.lz4.Lz4JavaCompressor;
import io.airlift.compress.v3.lz4.Lz4JavaDecompressor;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.lz4.LZ4Format;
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
 * LZ4 raw decoding: libcompress against aircompressor. Scores are operations per second; multiply by the input size
 * for bytes per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class LZ4DecodeBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] block;
    private byte[] output;
    private Decompressor ours;
    private Lz4JavaDecompressor air;

    @Setup(Level.Trial)
    public void setup() {
        final var original = Inputs.load(input);
        final var compressor = new Lz4JavaCompressor();
        final var buffer = new byte[compressor.maxCompressedLength(original.length)];
        block = Arrays.copyOf(buffer, compressor.compress(original, 0, original.length, buffer, 0, buffer.length));
        output = new byte[original.length];
        ours = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW)).decompressor();
        air = new Lz4JavaDecompressor();
        final var check = new byte[original.length];
        if (ours.decompress(block, 0, block.length, check, 0, check.length).value() != original.length
                || !Arrays.equals(check, original)) {
            throw new IllegalStateException("libcompress does not decode " + input);
        }
    }

    @Benchmark
    public int ours() {
        return ours.decompress(block, 0, block.length, output, 0, output.length).value();
    }

    @Benchmark
    public int aircompressor() {
        return air.decompress(block, 0, block.length, output, 0, output.length);
    }
}
