package com.libdbm.compress.benchmarks;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import com.libdbm.compress.Compressor;
import com.libdbm.compress.Decompressor;
import com.libdbm.compress.deflate.DeflateCodec;
import com.libdbm.compress.deflate.DeflateOptions;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Raw DEFLATE: libcompress against the JDK's zlib-backed {@link Deflater} and {@link Inflater}, at levels 1, 6 and
 * 9. Both decoders decode zlib's stream. Scores are operations per second.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 10, time = 1)
public class DeflateBenchmark {

    @Param({"world192.txt", "bible.txt", "house.jpg", "geo.protodata", "random 1M", "zeros 1M", "period7 1M",
            "page 1K", "page 8K", "page 64K", "page 1M"})
    private String input;

    @Param({"1", "6", "9"})
    private int level;

    private byte[] original;
    private byte[] stream;
    private byte[] output;
    private byte[] compressed;
    private DeflateCodec codec;
    private Compressor ours;
    private Decompressor restorer;
    private Deflater deflater;
    private Inflater inflater;

    @Setup(Level.Trial)
    public void setup() {
        original = Inputs.load(input);
        codec = new DeflateCodec(DeflateOptions.defaults().withLevel(level));
        ours = codec.compressor();
        restorer = codec.decompressor();
        // zlib's stored blocks on incompressible input are a few bytes per 16K larger than our bound.
        compressed = new byte[codec.bound(original.length) + (original.length >>> 9) + 64];
        deflater = new Deflater(level, true);
        inflater = new Inflater(true);
        stream = Arrays.copyOf(compressed, zlib());
        if (!deflater.finished()) {
            throw new IllegalStateException("zlib output does not fit the buffer: " + input);
        }
        output = new byte[original.length];
        if (!Arrays.equals(codec.decompress(stream).value(), original)) {
            throw new IllegalStateException("libcompress does not decode " + input);
        }
    }

    @TearDown(Level.Trial)
    public void teardown() {
        deflater.end();
        inflater.end();
    }

    @Benchmark
    public int oursCompress() {
        return ours.compress(original, 0, original.length, compressed, 0);
    }

    @Benchmark
    public int zlibCompress() {
        return zlib();
    }

    @Benchmark
    public int oursDecompress() {
        return restorer.decompress(stream, 0, stream.length, output, 0, output.length).value();
    }

    @Benchmark
    public int oneShot() {
        return codec.decompress(stream).value().length;
    }

    @Benchmark
    public int zlibDecompress() throws DataFormatException {
        inflater.reset();
        inflater.setInput(stream);
        return inflater.inflate(output);
    }

    private int zlib() {
        deflater.reset();
        deflater.setInput(original);
        deflater.finish();
        return deflater.deflate(compressed);
    }
}
