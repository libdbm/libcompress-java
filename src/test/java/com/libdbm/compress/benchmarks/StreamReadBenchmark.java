package com.libdbm.compress.benchmarks;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Codec;
import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.lz4.LZ4Codec;
import com.libdbm.compress.snappy.SnappyCodec;
import com.libdbm.compress.snappy.SnappyFormat;
import com.libdbm.compress.snappy.SnappyOptions;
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
 * Stream decompression of each stream codec at its defaults: one stream per operation, read through
 * {@code Codec.input} in 8KB reads. Each codec reads its own output. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class StreamReadBenchmark {

    @Param({"snappy", "lz4", "zstd", "brotli", "gzip"})
    private String codec;

    @Param({"world192.txt", "bible.txt", "house.jpg", "random 1M", "zeros 1M", "period7 1M", "page 1M"})
    private String input;

    private Codec target;
    private byte[] stream;
    private final byte[] buffer = new byte[8192];

    @Setup(Level.Trial)
    public void setup() {
        target = switch (codec) {
            case "snappy" -> new SnappyCodec(SnappyOptions.defaults().withFormat(SnappyFormat.FRAMED));
            case "lz4" -> new LZ4Codec();
            case "zstd" -> new ZSTDCodec();
            case "brotli" -> new BrotliCodec();
            case "gzip" -> new GZIPCodec();
            default -> throw new IllegalArgumentException("unknown codec: " + codec);
        };
        stream = target.compress(Inputs.load(input));
    }

    @Benchmark
    public long oursStream() throws IOException {
        try (var in = target.input(new ByteArrayInputStream(stream))) {
            var total = 0L;
            for (var read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                total += read;
            }
            return total;
        }
    }
}
