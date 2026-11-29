package com.libdbm.compress.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Length-limited Huffman code lengths: completeness, the length limit, unused and single symbols. */
class LengthsTests {

    /** Fibonacci frequencies: the worst case for code length, an unconstrained tree of depth {@code count - 1}. */
    private static int[] fibonacci(final int count) {
        final var values = new int[count];
        values[0] = 1;
        values[1] = 1;
        for (var i = 2; i < count; i++) {
            values[i] = values[i - 1] + values[i - 2];
        }
        return values;
    }

    /** The Kraft sum scaled to {@code most} bits: exactly {@code 2^most} for a complete prefix code. */
    private static long kraft(final int[] lengths, final int most) {
        var sum = 0L;
        for (final var length : lengths) {
            if (length > 0) {
                sum += 1L << (most - length);
            }
        }
        return sum;
    }

    @Test
    void testDeepTreesAreCompleteAndWithinTheLimit() {
        for (final var most : new int[] {7, 11, 15}) {
            for (var count = 16; count <= 40; count++) {
                final var lengths = Lengths.limited(fibonacci(count), most);
                for (final var length : lengths) {
                    assertTrue(length > 0 && length <= most, "count " + count + " limit " + most);
                }
                assertEquals(1L << most, kraft(lengths, most), "count " + count + " limit " + most);
            }
        }
    }

    @Test
    void testOptimalLengthsAreKeptWhenNoLimitingIsNeeded() {
        assertArrayEquals(new int[] {1, 2, 3, 4, 4}, Lengths.limited(new int[] {8, 4, 2, 1, 1}, 15));
    }

    @Test
    void testUnusedSymbolsStayAtLengthZero() {
        assertArrayEquals(new int[] {0, 1, 0, 1, 0}, Lengths.limited(new int[] {0, 5, 0, 3, 0}, 15));
    }

    @Test
    void testASingleSymbolGetsAOneBitCode() {
        assertArrayEquals(new int[] {0, 1, 0}, Lengths.limited(new int[] {0, 9, 0}, 15));
    }

    @Test
    void testAnAlphabetThatCannotFitIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> Lengths.limited(new int[] {1, 1, 1, 1, 1, 1, 1, 1, 1}, 3));
        assertThrows(IllegalArgumentException.class, () -> Lengths.limited(new int[] {1}, 0));
        assertThrows(IllegalArgumentException.class, () -> Lengths.limited(new int[] {1}, -2));
    }

    @Test
    void testAMaxValueFrequencyIsHalvedToFitTheLimit() {
        final var frequencies = fibonacci(20);
        frequencies[frequencies.length - 1] = Integer.MAX_VALUE;
        final var lengths = Lengths.limited(frequencies, 7);
        for (final var length : lengths) {
            assertTrue(length > 0 && length <= 7);
        }
        assertEquals(1L << 7, kraft(lengths, 7));
    }

    @Test
    void testFrequenciesNearIntegerMaxValueKeepTheOptimalTree() {
        // The optimal tree merges the 1s, then their pair with one MAX_VALUE, then the other two MAX_VALUEs. In int
        // arithmetic the second merge wraps negative and the tree comes out as lengths 1, 2, 3, 4, 4.
        final var max = Integer.MAX_VALUE;
        assertArrayEquals(new int[] {2, 2, 2, 3, 3}, Lengths.limited(new int[] {max, max, max, 1, 1}, 15));
    }
}
