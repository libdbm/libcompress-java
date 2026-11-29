package org.libdbm.compress.benchmarks;

import io.airlift.compress.v3.lz4.Lz4JavaCompressor;
import io.airlift.compress.v3.snappy.SnappyJavaCompressor;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import org.libdbm.compress.Codec;
import org.libdbm.compress.deflate.DeflateCodec;
import org.libdbm.compress.deflate.DeflateOptions;
import org.libdbm.compress.lz4.LZ4Codec;
import org.libdbm.compress.lz4.LZ4Format;
import org.libdbm.compress.lz4.LZ4Options;
import org.libdbm.compress.snappy.SnappyCodec;

/**
 * Prints the size tables other than Zstd's ({@link Sizes}): LZ4 L1 and Snappy per benchmark input against
 * aircompressor, LZ4 levels 2-9 against the {@code lz4} tool, and DEFLATE levels 1, 6 and 9 against zlib, over the
 * corpus. Run from the repository root with {@code mvn -Pbench test-compile exec:exec
 * -Dbench.main=org.libdbm.compress.benchmarks.Ratios}.
 */
public final class Ratios {

    private Ratios() {
    }

    /**
     * Prints the tables as Markdown.
     *
     * @param args unused
     * @throws IOException if the corpus or the tool fails
     * @throws InterruptedException if the tool is interrupted
     */
    public static void main(final String[] args) throws IOException, InterruptedException {
        final var out = new PrintStream(System.out, true);
        final var lz4 = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW));
        final var snappy = new SnappyCodec();
        final var air = new Lz4JavaCompressor();
        final var unair = new SnappyJavaCompressor();
        out.println("| input | LZ4 L1 | aircompressor | ratio | Snappy | aircompressor | ratio |");
        out.println("|---|---|---|---|---|---|---|");
        for (final var name : Inputs.NAMES.split(",")) {
            final var data = Inputs.load(name);
            final var ours = lz4.compress(data).length;
            final var theirs = air.compress(data, 0, data.length, new byte[air.maxCompressedLength(data.length)], 0,
                    air.maxCompressedLength(data.length));
            final var mine = snappy.compress(data).length;
            final var other = unair.compress(data, 0, data.length, new byte[unair.maxCompressedLength(data.length)],
                    0, unair.maxCompressedLength(data.length));
            out.printf("| %s | %,d | %,d | %.4f | %,d | %,d | %.4f |%n", name, ours, theirs, (double) ours / theirs,
                    mine, other, (double) mine / other);
        }
        final List<byte[]> files;
        final var root = Path.of(System.getProperty("corpus", "src/test/resources/corpus"));
        try (Stream<Path> paths = Files.walk(root)) {
            files = paths.filter(Files::isRegularFile).sorted().map(Ratios::read).toList();
        }
        out.println();
        out.println("| LZ4 level | libcompress frame | lz4 tool | ratio |");
        out.println("|---|---|---|---|");
        for (var level = 2; level <= 9; level++) {
            final var codec = new LZ4Codec(LZ4Options.defaults().withLevel(level));
            final var ours = total(codec, files);
            var tool = 0L;
            for (final var data : files) {
                tool += Sizes.run(List.of("lz4", "-c", "-q", "-" + level), data);
            }
            out.printf("| %d | %,d | %,d | %.4f |%n", level, ours, tool, (double) ours / tool);
        }
        out.println();
        out.println("| DEFLATE level | libcompress | zlib | ratio |");
        out.println("|---|---|---|---|");
        for (final var level : new int[] {1, 6, 9}) {
            final var ours = total(new DeflateCodec(DeflateOptions.defaults().withLevel(level)), files);
            var zlib = 0L;
            for (final var data : files) {
                zlib += deflate(data, level);
            }
            out.printf("| %d | %,d | %,d | %.4f |%n", level, ours, zlib, (double) ours / zlib);
        }
    }

    private static long total(final Codec codec, final List<byte[]> files) {
        var total = 0L;
        for (final var data : files) {
            total += codec.compress(data).length;
        }
        return total;
    }

    private static long deflate(final byte[] data, final int level) {
        final var deflater = new Deflater(level, true);
        deflater.setInput(data);
        deflater.finish();
        final var buffer = new byte[64 * 1024];
        var total = 0L;
        while (!deflater.finished()) {
            total += deflater.deflate(buffer);
        }
        deflater.end();
        return total;
    }

    private static byte[] read(final Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (final IOException error) {
            throw new IllegalStateException(error);
        }
    }
}
