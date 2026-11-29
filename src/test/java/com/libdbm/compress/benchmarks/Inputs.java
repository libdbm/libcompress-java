package com.libdbm.compress.benchmarks;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

/**
 * The benchmark inputs: four corpus files, three synthetic 1M inputs, and pages of 1K to 1M cut from the start of
 * {@code world192.txt}. Corpus files are read from the directory in the {@code corpus} system property (default
 * {@code src/test/resources/corpus}, for runs from the repository root).
 */
final class Inputs {

    /** Every input name, for {@code @Param}. */
    static final String NAMES = "world192.txt,bible.txt,house.jpg,geo.protodata,random 1M,zeros 1M,period7 1M,"
            + "page 1K,page 8K,page 64K,page 1M";

    private Inputs() {
    }

    static byte[] load(final String name) {
        return switch (name) {
            case "world192.txt" -> read("large/world192.txt");
            case "bible.txt" -> read("large/bible.txt");
            case "house.jpg" -> read("house.jpg");
            case "geo.protodata" -> read("geo.protodata");
            case "random 1M" -> {
                final var bytes = new byte[1 << 20];
                new Random(123).nextBytes(bytes);
                yield bytes;
            }
            case "zeros 1M" -> new byte[1 << 20];
            case "period7 1M" -> {
                final var bytes = new byte[1 << 20];
                for (var i = 0; i < bytes.length; i++) {
                    bytes[i] = (byte) (i % 7);
                }
                yield bytes;
            }
            case "page 1K" -> page(1 << 10);
            case "page 8K" -> page(8 << 10);
            case "page 64K" -> page(64 << 10);
            case "page 1M" -> page(1 << 20);
            default -> throw new IllegalArgumentException("unknown input: " + name);
        };
    }

    private static byte[] page(final int size) {
        return Arrays.copyOf(read("large/world192.txt"), size);
    }

    private static byte[] read(final String path) {
        final var root = Path.of(System.getProperty("corpus", "src/test/resources/corpus"));
        try {
            return Files.readAllBytes(root.resolve(path));
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
