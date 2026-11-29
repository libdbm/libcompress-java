package com.libdbm.compress.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * The test corpus, the reference-tool fixtures, and the shared test inputs. Paths are relative to the module
 * directory, where surefire runs.
 */
public final class Corpus {

    /** The corpus root. */
    public static final Path ROOT = Path.of("src/test/resources/corpus");

    /** The fixtures root: {@code gzip}, {@code lz4}, {@code parquet}, {@code snappy} and {@code zstd}. */
    public static final Path FIXTURES = Path.of("src/test/resources/fixtures");

    private Corpus() {
    }

    /**
     * Every corpus file, as a path relative to {@link #ROOT}, sorted.
     *
     * @return the names
     */
    public static List<String> names() {
        try (Stream<Path> files = Files.walk(ROOT)) {
            return files.filter(Files::isRegularFile).map(path -> ROOT.relativize(path).toString()).sorted()
                    .toList();
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /**
     * The bytes of the corpus file {@code name}.
     *
     * @param name the path relative to {@link #ROOT}
     * @return the contents
     */
    public static byte[] read(final String name) {
        return bytes(ROOT.resolve(name));
    }

    /**
     * The bytes of the fixture {@code name}.
     *
     * @param name the path relative to {@link #FIXTURES}, as {@code "lz4/html.lz4"}
     * @return the contents
     */
    public static byte[] fixture(final String name) {
        return bytes(FIXTURES.resolve(name));
    }

    /**
     * Deterministic pseudo-random bytes from a linear congruential generator, so every run sees the same inputs.
     *
     * @param length the number of bytes
     * @param seed the generator seed
     * @return the bytes
     */
    public static byte[] random(final int length, final int seed) {
        final var output = new byte[length];
        var state = seed;
        for (var i = 0; i < length; i++) {
            state = (state * 1103515245 + 12345) & 0x7FFFFFFF;
            output[i] = (byte) (state >> 16);
        }
        return output;
    }

    /**
     * Deterministic pseudo-random bytes with the default seed {@code 0x12345678}.
     *
     * @param length the number of bytes
     * @return the bytes
     */
    public static byte[] random(final int length) {
        return random(length, 0x12345678);
    }

    /**
     * The edge cases every codec is tested on.
     *
     * @return the inputs by name
     */
    public static Map<String, byte[]> edges() {
        final var edges = new LinkedHashMap<String, byte[]>();
        edges.put("empty", new byte[0]);
        edges.put("single byte", new byte[] {0x42});
        edges.put("all zeros", new byte[4096]);
        edges.put("incompressible", random(4096));
        final var values = new byte[256];
        for (var i = 0; i < 256; i++) {
            values[i] = (byte) i;
        }
        edges.put("all byte values", values);
        final var fox = "the quick brown fox ".getBytes(StandardCharsets.US_ASCII);
        final var repetitive = new byte[200_000];
        for (var i = 0; i < repetitive.length; i++) {
            repetitive[i] = fox[i % fox.length];
        }
        edges.put("large repetitive", repetitive);
        return edges;
    }

    private static byte[] bytes(final Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
