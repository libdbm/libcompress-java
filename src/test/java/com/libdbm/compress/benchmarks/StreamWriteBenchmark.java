package com.libdbm.compress.benchmarks;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Codec;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.deflate.GZIPOptions;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.lz4.LZ4Options;
import com.libdbm.compress.zstd.ZSTDCodec;
import com.libdbm.compress.zstd.ZSTDOptions;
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
 * Stream compression of inputs that span several blocks: Zstd, LZ4 high compression and GZIP, one stream per
 * operation, written in one call to a sink that only counts. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class StreamWriteBenchmark {

    @Param({"zstd 1", "zstd 3", "zstd 9", "lz4 9", "gzip 6"})
    private String codec;

    @Param({"world192.txt", "bible.txt", "house.jpg", "random 1M", "zeros 1M", "period7 1M", "page 1M"})
    private String input;

    private byte[] original;
    private Codec target;
    private final Counter sink = new Counter();

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        final var level = Integer.parseInt(codec.substring(codec.indexOf(' ') + 1));
        target = switch (codec.substring(0, codec.indexOf(' '))) {
            case "zstd" -> new ZSTDCodec(ZSTDOptions.defaults().withLevel(level));
            case "lz4" -> new LZ4Codec(LZ4Options.defaults().withLevel(level));
            case "gzip" -> new GZIPCodec(GZIPOptions.defaults().withLevel(level));
            default -> throw new IllegalArgumentException("unknown codec: " + codec);
        };
    }

    @Benchmark
    public long oursStream() throws IOException {
        sink.count = 0;
        try (var out = target.output(sink)) {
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
