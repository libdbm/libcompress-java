package org.libdbm.compress.support;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.Codec;
import org.libdbm.compress.Compressor;
import org.libdbm.compress.Decompressor;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Limits;
import org.libdbm.compress.Result;
import org.libdbm.compress.noop.NoopCodec;
import org.opentest4j.AssertionFailedError;

/** The fuzz harness passes a correct codec and catches the defects it exists for. */
class FuzzTests {

    private static final List<byte[]> INPUTS = List.of(Corpus.read("canterbury/alice29.txt"), Corpus.random(5000),
            new byte[0], new byte[] {1, 2, 3});

    /**
     * Noop with a defect: a decode that runs {@code fault} (which throws) on some inputs, or, when it is null, output
     * cut short as an {@code Ok}.
     */
    private record Broken(Codec inner, Runnable fault) implements Codec {

        @Override
        public String name() {
            return "BROKEN";
        }

        @Override
        public int bound(final int length) {
            return inner.bound(length);
        }

        @Override
        public Compressor compressor() {
            return inner.compressor();
        }

        @Override
        public Decompressor decompressor() {
            return inner.decompressor();
        }

        @Override
        public byte[] compress(final byte[] input) {
            return inner.compress(input);
        }

        @Override
        public Result<byte[], ErrorDetails> decompress(final byte[] input) {
            if (fault != null && input.length > 0 && input[0] == 0) {
                fault.run();
            }
            return fault != null || input.length < 2 ? inner.decompress(input)
                    : Result.ok(Arrays.copyOf(input, input.length - 1));
        }

        @Override
        public Result<byte[], ErrorDetails> decompress(final byte[] input, final int size) {
            return inner.decompress(input, size);
        }

        @Override
        public boolean streaming() {
            return inner.streaming();
        }

        @Override
        public OutputStream output(final OutputStream sink) {
            return inner.output(sink);
        }

        @Override
        public InputStream input(final InputStream source) {
            return inner.input(source);
        }
    }

    @Test
    void testACorrectCodecPasses() {
        final var codec = new NoopCodec();
        Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, INPUTS));
    }

    @Test
    void testADecodeThatThrowsFails() {
        final var codec = new Broken(new NoopCodec(), () -> {
            throw new ArrayIndexOutOfBoundsException("a missing bounds check");
        });
        assertThrows(AssertionFailedError.class, () -> Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, INPUTS)));
    }

    @Test
    void testADecodeThatThrowsAnErrorFailsNamingTheSeed() {
        final var codec = new Broken(new NoopCodec(), () -> {
            throw new StackOverflowError("unbounded recursion");
        });
        final var failure = assertThrows(AssertionFailedError.class,
                () -> Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, INPUTS)));
        assertTrue(failure.getMessage().contains("seed "), failure.getMessage());
    }

    @Test
    void testAPartialOkFails() {
        final var codec = new Broken(new NoopCodec(), null);
        assertThrows(AssertionFailedError.class, () -> Fuzz.check(codec, Limits.DEFAULT, Fuzz.samples(codec, INPUTS)));
    }

    @Test
    void testOutputBeyondTheLimitFails() {
        final var codec = new NoopCodec(1 << 20);
        assertThrows(AssertionFailedError.class, () -> Fuzz.check(codec, 100, Fuzz.samples(codec, INPUTS)));
    }
}
