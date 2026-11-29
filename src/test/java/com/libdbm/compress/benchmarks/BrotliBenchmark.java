package com.libdbm.compress.benchmarks;

import java.util.concurrent.TimeUnit;
import com.libdbm.compress.Codec;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.brotli.BrotliOptions;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.deflate.GZIPOptions;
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
 * Brotli at levels 1, 6 and 11 against libcompress's GZIP at its default level 6, the codec Brotli usually replaces.
 * There is no pure-Java Brotli encoder to compare with. Each decoder decodes its own codec's output. Scores are
 * operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class BrotliBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    @Param({"brotli 1", "brotli 6", "brotli 11", "gzip 6"})
    private String codec;

    private byte[] original;
    private byte[] compressed;
    private byte[] encoded;
    private byte[] output;
    private Compressor compressor;
    private Decompressor decompressor;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        final var level = Integer.parseInt(codec.substring(codec.indexOf(' ') + 1));
        final Codec chosen = codec.startsWith("brotli") ? new BrotliCodec(BrotliOptions.defaults().withLevel(level))
                : new GZIPCodec(GZIPOptions.defaults().withLevel(level));
        encoded = chosen.compress(original);
        compressed = new byte[chosen.bound(original.length)];
        output = new byte[original.length];
        compressor = chosen.compressor();
        decompressor = chosen.decompressor();
    }

    @Benchmark
    public int compress() {
        return compressor.compress(original, 0, original.length, compressed, 0);
    }

    @Benchmark
    public int decompress() {
        return decompressor.decompress(encoded, 0, encoded.length, output, 0, output.length).value();
    }
}
