package com.libdbm.compress.benchmarks;

import java.util.concurrent.TimeUnit;
import com.libdbm.compress.hash.XXH32;
import com.libdbm.compress.hash.XXH64;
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
 * XXH32 and XXH64 over a whole input in one {@code update}, as the LZ4 and Zstd streams use them for content
 * checksums. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class XXHBenchmark {

    @Param({"world192.txt", "bible.txt", "page 1M"})
    private String input;

    private byte[] data;

    @Setup(Level.Trial)
    public void setup() {
        data = Inputs.load(input);
    }

    @Benchmark
    public int xxh32() {
        final var hash = new XXH32(0);
        hash.update(data, 0, data.length);
        return hash.digest();
    }

    @Benchmark
    public long xxh64() {
        final var hash = new XXH64(0);
        hash.update(data, 0, data.length);
        return hash.digest();
    }
}
