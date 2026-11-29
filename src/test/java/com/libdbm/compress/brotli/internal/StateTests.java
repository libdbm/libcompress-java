package com.libdbm.compress.brotli.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.util.Random;
import org.junit.jupiter.api.Test;

/** The overlapping copy the decoder uses for backward references. */
class StateTests {

    @Test
    void testCopiesEqualAByteLoopAtEveryShortDistance() {
        final var random = new Random(7);
        for (var distance = 1; distance <= 40; distance++) {
            for (var length = 1; length <= 300; length++) {
                final var expected = new byte[64 + length];
                random.nextBytes(expected);
                final var actual = expected.clone();
                final var to = 48;
                for (var i = 0; i < length && to - distance >= 0; i++) {
                    expected[to + i] = expected[to - distance + i];
                }
                if (to - distance >= 0) {
                    State.copy(actual, to - distance, to, length);
                }
                assertArrayEquals(expected, actual, "distance " + distance + ", length " + length);
            }
        }
    }
}
