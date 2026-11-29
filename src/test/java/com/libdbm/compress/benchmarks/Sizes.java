package com.libdbm.compress.benchmarks;

import io.airlift.compress.v3.zstd.ZstdJavaCompressor;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import com.libdbm.compress.zstd.ZSTDCodec;
import com.libdbm.compress.zstd.ZSTDOptions;

/**
 * Prints the total compressed size of the corpus for Zstd: libcompress at every level, aircompressor at level 3,
 * and the {@code zstd} tool at every level. Run with {@code mvn -Pbench test-compile exec:exec
 * -Dbench.main=com.libdbm.compress.benchmarks.Sizes}; the corpus directory is the {@code corpus} system property.
 */
public final class Sizes {

    private Sizes() {
    }

    /**
     * Prints the size table as Markdown.
     *
     * @param args the levels to measure, without the zstd tool; all 22 levels with the tool when empty
     * @throws IOException if the corpus or the tool fails
     * @throws InterruptedException if the tool is interrupted
     */
    public static void main(final String[] args) throws IOException, InterruptedException {
        final var root = Path.of(System.getProperty("corpus", "src/test/resources/corpus"));
        final List<byte[]> files;
        try (Stream<Path> paths = Files.walk(root)) {
            files = paths.filter(Files::isRegularFile).sorted().map(Sizes::read).toList();
        }
        final var out = new PrintStream(System.out, true);
        var original = 0L;
        var air = 0L;
        final var compressor = new ZstdJavaCompressor();
        for (final var data : files) {
            original += data.length;
            final var buffer = new byte[compressor.maxCompressedLength(data.length)];
            air += compressor.compress(data, 0, data.length, buffer, 0, buffer.length);
        }
        out.println("Corpus: " + files.size() + " files, " + original + " bytes; aircompressor L3: " + air);
        out.println();
        out.println("| level | libcompress | zstd tool | libcompress / zstd |");
        out.println("|---|---|---|---|");
        final var levels = args.length == 0 ? IntStream.rangeClosed(1, 22).toArray()
                : Arrays.stream(args).mapToInt(Integer::parseInt).toArray();
        for (final var level : levels) {
            final var codec = new ZSTDCodec(ZSTDOptions.defaults().withLevel(level));
            var ours = 0L;
            var tool = 0L;
            for (final var data : files) {
                ours += codec.compress(data).length;
                tool += args.length == 0 ? zstd(data, level) : 1;
            }
            out.printf("| %d | %,d | %,d | %.3f |%n", level, ours, tool, (double) ours / tool);
        }
    }

    private static byte[] read(final Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (final IOException error) {
            throw new IllegalStateException(error);
        }
    }

    private static long zstd(final byte[] data, final int level) throws IOException, InterruptedException {
        return run(level > 19 ? List.of("zstd", "-c", "-q", "--ultra", "-" + level)
                : List.of("zstd", "-c", "-q", "-" + level), data);
    }

    /**
     * The size of what {@code command} writes for {@code data} on its standard input.
     *
     * @param command the tool and its arguments
     * @param data the input
     * @return the output's length
     * @throws IOException if the tool fails to start
     * @throws InterruptedException if the tool is interrupted
     */
    static long run(final List<String> command, final byte[] data) throws IOException, InterruptedException {
        final var process = new ProcessBuilder(command).start();
        final var writer = Thread.ofVirtual().start(() -> {
            try (var stdin = process.getOutputStream()) {
                stdin.write(data);
            } catch (final IOException ignored) {
                // The size read below reports the failure.
            }
        });
        final var size = process.getInputStream().readAllBytes().length;
        writer.join();
        process.waitFor();
        return size;
    }
}
