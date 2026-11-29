package org.libdbm.compress.support;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.libdbm.compress.Codec;
import org.libdbm.compress.CompressionException;

/**
 * The decode-boundary fuzz check. Every valid sample must round-trip; every mutation of it must decode to
 * {@code Ok} or {@code Err} through the block API (never throw, never exceed the limit) and to bytes or a
 * {@link CompressionException} through the stream API.
 *
 * <p>The mutation count per sample is the {@code fuzz.count} system property (the {@code fuzz} profile raises it)
 * divided among the samples. The seed is {@code fuzz.seed}, or 42 for the default count and a time-based seed under
 * the {@code fuzz} profile; every failure message names it, including one for an {@link Error} such as a stack
 * overflow. The harness's own assertion failures pass through unchanged, since their messages already name it.
 */
public final class Fuzz {

    /** The default {@code fuzz.count}, as in the parent POM. */
    private static final int COUNT = 2000;

    private Fuzz() {
    }

    /**
     * A valid input and its compressed form.
     *
     * @param original the uncompressed bytes
     * @param compressed the bytes the codec produced for them
     */
    public record Sample(byte[] original, byte[] compressed) {
    }

    /**
     * Samples for {@code inputs}, compressed with {@code codec}.
     *
     * @param codec the codec under test
     * @param inputs the uncompressed inputs
     * @return the samples
     */
    public static List<Sample> samples(final Codec codec, final List<byte[]> inputs) {
        return inputs.stream().map(input -> new Sample(input, codec.compress(input))).toList();
    }

    /**
     * Runs the check on {@code samples}.
     *
     * @param codec the codec under test
     * @param limit the codec's decode limit
     * @param samples valid samples to mutate
     */
    public static void check(final Codec codec, final long limit, final List<Sample> samples) {
        final var count = Integer.getInteger("fuzz.count", COUNT);
        final var seed = Long.getLong("fuzz.seed", count > COUNT ? System.nanoTime() : 42L);
        final var mutations = new Mutations(seed);
        final var streams = streams(codec);
        final var trials = Math.max(1, count / samples.size());
        for (var index = 0; index < samples.size(); index++) {
            final var sample = samples.get(index);
            final var label = codec.name() + " sample " + index + " seed " + seed;
            assertArrayEquals(sample.original(), codec.decompress(sample.compressed()).value(), label);
            assertArrayEquals(sample.original(), codec.decompress(sample.compressed(), sample.original().length)
                    .value(), label);
            for (var trial = 0; trial < trials; trial++) {
                final var corrupt = mutations.next(sample.compressed());
                final var context = label + " trial " + trial;
                block(codec, limit, sample, corrupt, context);
                if (streams) {
                    stream(codec, limit, corrupt, context);
                }
            }
        }
    }

    private static void block(final Codec codec, final long limit, final Sample sample, final byte[] corrupt,
            final String context) {
        try {
            final var result = codec.decompress(corrupt);
            if (result.ok()) {
                assertTrue(result.value().length <= limit, context + ": output beyond the limit");
            }
            final var exact = codec.decompress(corrupt, sample.original().length);
            if (exact.ok()) {
                assertEquals(sample.original().length, exact.value().length, context + ": wrong exact size");
            }
        } catch (final AssertionError failure) {
            throw failure;
        } catch (final RuntimeException | Error error) {
            fail(context + ": block decode threw " + error, error);
        }
    }

    private static void stream(final Codec codec, final long limit, final byte[] corrupt, final String context) {
        try (InputStream input = codec.input(new ByteArrayInputStream(corrupt))) {
            final var buffer = new byte[8192];
            var total = 0L;
            for (var read = input.read(buffer); read >= 0; read = input.read(buffer)) {
                total += read;
                assertTrue(total <= limit, context + ": stream output beyond the limit");
            }
        } catch (final CompressionException expected) {
            // A malformed stream is reported this way.
        } catch (final AssertionError failure) {
            throw failure;
        } catch (final IOException | RuntimeException | Error error) {
            fail(context + ": stream decode threw " + error, error);
        }
    }

    private static boolean streams(final Codec codec) {
        try {
            codec.input(new ByteArrayInputStream(new byte[0])).close();
            return true;
        } catch (final UnsupportedOperationException | IOException absent) {
            return false;
        }
    }
}
