package com.libdbm.compress.benchmarks;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import com.libdbm.compress.deflate.GZIPCodec;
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
 * GZIP stream decoding: one member, written by libcompress at the default level, read through
 * {@link GZIPCodec#input} and through the JDK's zlib-backed {@link GZIPInputStream}, 8KB at a time. The one-shot
 * {@code decompress} of the same member is the speed the stream reader should reach. Scores are operations per
 * second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class GZIPStreamBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    private byte[] member;
    private GZIPCodec codec;
    private final byte[] buffer = new byte[8192];

    @Setup(Level.Trial)
    public void setup() {
        codec = new GZIPCodec();
        member = codec.compress(Inputs.load(input));
    }

    @Benchmark
    public long oursStream() throws IOException {
        try (var in = codec.input(new ByteArrayInputStream(member))) {
            return drain(in);
        }
    }

    @Benchmark
    public long jdkStream() throws IOException {
        try (var in = new GZIPInputStream(new ByteArrayInputStream(member), 65536)) {
            return drain(in);
        }
    }

    @Benchmark
    public int oursDecompress() {
        return codec.decompress(member).value().length;
    }

    private long drain(final InputStream in) throws IOException {
        var total = 0L;
        for (var read = in.read(buffer); read >= 0; read = in.read(buffer)) {
            total += read;
        }
        return total;
    }
}
