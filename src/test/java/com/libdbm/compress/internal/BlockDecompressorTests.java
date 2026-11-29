package com.libdbm.compress.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.Kind;

/** The decode boundary: {@link Malformed} conversion, limits and the growing output of {@link Blocks}. */
class BlockDecompressorTests {

    /**
     * Expands each input byte {@code n} into {@code n} copies of itself; 0 is malformed, 127 exceeds a hard limit (a
     * window), and a negative byte is a defect.
     */
    private static final class Expander extends BlockDecompressor {

        private final List<Integer> capacities = new ArrayList<>();

        Expander(final long limit) {
            super(limit);
        }

        @Override
        protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position, final int capacity) {
            capacities.add(capacity);
            var index = position;
            for (var i = offset; i < offset + length; i++) {
                final var value = input[i];
                if (value < 0) {
                    output[output.length] = value; // a decoder defect: a missing bounds check
                }
                if (value == 0) {
                    throw new Malformed(Kind.FORMAT, "zero byte at " + i);
                }
                if (value == 127) {
                    throw Malformed.window(1 << 20, 1024);
                }
                if (index - position + value > capacity) {
                    throw Malformed.limit(capacity);
                }
                for (var j = 0; j < value; j++) {
                    output[index++] = value;
                }
            }
            return index - position;
        }
    }

    @Test
    void testMalformedBecomesAnErrAtTheBoundary() {
        final var error = new Expander(100).decompress(new byte[] {2, 0}, 0, 2, new byte[10], 0, 10).error();
        assertEquals(Kind.FORMAT, error.kind());
        assertEquals("zero byte at 1", error.message());
    }

    @Test
    void testTheLimitCapsTheCallersCapacity() {
        final var expander = new Expander(3);
        final var error = expander.decompress(new byte[] {4}, 0, 1, new byte[10], 0, 10).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals(List.of(3), expander.capacities);
    }

    @Test
    void testOtherExceptionsPropagate() {
        final var expander = new Expander(100);
        assertThrows(ArrayIndexOutOfBoundsException.class,
                () -> expander.decompress(new byte[] {-1}, 0, 1, new byte[4], 0, 4));
    }

    @Test
    void testGrowDoublesTheCapacityUntilTheOutputFits() {
        final var expander = new Expander(1000);
        final var output = Blocks.grow(expander, new byte[] {100, 100, 100}, 1000, 16).value();
        assertEquals(300, output.length);
        assertEquals(List.of(16, 32, 64, 128, 256, 512), expander.capacities);
    }

    @Test
    void testGrowStopsAtTheLimitAndNamesIt() {
        final var expander = new Expander(250);
        final var error = Blocks.grow(expander, new byte[] {100, 100, 100}, 250, 64).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals("decompressed size exceeds the limit of 250 bytes", error.message());
        assertEquals(List.of(64, 128, 250), expander.capacities);
    }

    @Test
    void testGrowPassesOtherErrorsThrough() {
        final var error = Blocks.grow(new Expander(100), new byte[] {0}, 100, 16).error();
        assertEquals(Kind.FORMAT, error.kind());
    }

    @Test
    void testExactKeepsTheMessageOfAHardLimit() {
        final var hard = Blocks.exact(new Expander(100), new byte[] {127}, 50, 100).error();
        assertEquals(Kind.LIMIT, hard.kind());
        assertEquals("frame window of 1048576 bytes exceeds the largest accepted window of 1024 bytes", hard.message());
        final var soft = Blocks.exact(new Expander(100), new byte[] {5}, 3, 100).error();
        assertEquals("decompressed size exceeds the expected size of 3 bytes", soft.message());
    }

    @Test
    void testExactReturnsTheArrayWhenTheSizeMatches() {
        assertArrayEquals(new byte[] {3, 3, 3}, Blocks.exact(new Expander(100), new byte[] {3}, 3, 100).value());
    }
}
