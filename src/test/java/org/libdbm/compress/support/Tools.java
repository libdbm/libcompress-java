package org.libdbm.compress.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Runs the reference command-line tools ({@code lz4}, {@code zstd}, {@code gzip}, {@code snzip}) on bytes, through
 * stdin and stdout. A test that needs a tool calls {@link #require(String)}, which skips the test when the tool is not
 * on {@code PATH}.
 */
public final class Tools {

    private Tools() {
    }

    /**
     * Whether {@code tool} is on {@code PATH}.
     *
     * @param tool the executable name
     * @return whether it can be run
     */
    private static boolean available(final String tool) {
        final var path = System.getenv("PATH");
        if (path == null) {
            return false;
        }
        for (final var directory : path.split(File.pathSeparator)) {
            if (Files.isExecutable(Path.of(directory, tool))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Skips the calling test unless {@code tool} is on {@code PATH}.
     *
     * @param tool the executable name
     */
    public static void require(final String tool) {
        assumeTrue(available(tool), tool + " is not on PATH");
    }

    /**
     * Runs {@code command} with {@code input} on stdin and returns its stdout, failing the test on a non-zero exit.
     *
     * @param input the bytes for stdin
     * @param command the command and its arguments
     * @return the bytes it wrote to stdout
     */
    public static byte[] run(final byte[] input, final String... command) {
        final var result = execute(input, command);
        assertEquals(0, result.status(), String.join(" ", command) + ": " + new String(result.errors()));
        return result.output();
    }

    /**
     * The outcome of a command.
     *
     * @param status the exit status
     * @param output what it wrote to stdout
     * @param errors what it wrote to stderr
     */
    public record Outcome(int status, byte[] output, byte[] errors) {
    }

    /**
     * Runs {@code command} with {@code input} on stdin, whatever its exit status.
     *
     * @param input the bytes for stdin
     * @param command the command and its arguments
     * @return the exit status and output
     */
    public static Outcome execute(final byte[] input, final String... command) {
        try {
            final var process = new ProcessBuilder(List.of(command)).start();
            final var output = CompletableFuture.supplyAsync(() -> drain(process.getInputStream()));
            final var errors = CompletableFuture.supplyAsync(() -> drain(process.getErrorStream()));
            try (var stdin = process.getOutputStream()) {
                stdin.write(input);
            }
            final var status = process.waitFor();
            return new Outcome(status, output.join(), errors.join());
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        } catch (final InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }
    }

    private static byte[] drain(final InputStream stream) {
        try (stream) {
            final var buffer = new ByteArrayOutputStream();
            stream.transferTo(buffer);
            return buffer.toByteArray();
        } catch (final IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
