package com.libdbm.compress.benchmarks;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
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
 * LZ4 level 1 stream compression: one frame of linked 4MB blocks per operation, written to a sink that only counts.
 * aircompressor has no linked-block stream encoder, so there is no reference. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class LZ4StreamBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] original;
    private LZ4Codec codec;
    private final Counter sink = new Counter();

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        codec = new LZ4Codec();
    }

    @Benchmark
    public long oursStream() throws IOException {
        sink.count = 0;
        try (var out = codec.output(sink)) {
            out.write(original);
        }
        return sink.count;
    }

    /** Counts the bytes written to it. */
    private static final class Counter extends OutputStream {

        private long count;

        @Override
        public void write(final int value) {
            count++;
        }

        @Override
        public void write(final byte[] bytes, final int offset, final int length) {
            count += length;
        }

        @Override
        public void close() {
        }
    }
}
