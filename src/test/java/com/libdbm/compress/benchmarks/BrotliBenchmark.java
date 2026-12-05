package com.libdbm.compress.benchmarks;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import com.libdbm.compress.Codec;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.brotli.BrotliCodec;
import com.libdbm.compress.brotli.BrotliOptions;
import com.libdbm.compress.deflate.GZIPCodec;
import com.libdbm.compress.deflate.GZIPOptions;
import org.brotli.dec.BrotliInputStream;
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
 * There is no pure-Java Brotli encoder to compare with. Each decoder decodes its own codec's output. The reference
 * decoder is org.brotli:dec for Brotli and the JDK's {@link GZIPInputStream} for GZIP. Scores are operations per
 * second.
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
    private Codec chosen;
    private Compressor compressor;
    private Decompressor decompressor;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        final var level = Integer.parseInt(codec.substring(codec.indexOf(' ') + 1));
        chosen = codec.startsWith("brotli") ? new BrotliCodec(BrotliOptions.defaults().withLevel(level))
                : new GZIPCodec(GZIPOptions.defaults().withLevel(level));
        encoded = chosen.compress(original);
        compressed = new byte[chosen.bound(original.length)];
        output = new byte[original.length];
        compressor = chosen.compressor();
        decompressor = chosen.decompressor();
        if (!Arrays.equals(chosen.decompress(encoded).value(), original)) {
            throw new IllegalStateException("libcompress does not decode " + input);
        }
        if (reference() != original.length || !Arrays.equals(output, original)) {
            throw new IllegalStateException("The reference does not decode " + input);
        }
    }

    @Benchmark
    public int compress() {
        return compressor.compress(original, 0, original.length, compressed, 0);
    }

    @Benchmark
    public int decompress() {
        return decompressor.decompress(encoded, 0, encoded.length, output, 0, output.length).value();
    }

    @Benchmark
    public int oneShot() {
        return chosen.decompress(encoded).value().length;
    }

    @Benchmark
    public int referenceDecompress() {
        return reference();
    }

    private int reference() {
        final var source = new ByteArrayInputStream(encoded);
        try (InputStream stream = codec.startsWith("brotli") ? new BrotliInputStream(source)
                : new GZIPInputStream(source)) {
            return stream.readNBytes(output, 0, output.length);
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
