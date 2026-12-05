package com.libdbm.compress.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The overlapping match copy shared by the LZ77 decoders. */
class MatchesTests {

    @Test
    void testEveryShortDistanceAndLengthRepeatsThePattern() {
        final var lengths = new int[96];
        for (var i = 0; i < 80; i++) {
            lengths[i] = i + 1;
        }
        System.arraycopy(new int[] {254, 255, 256, 257, 300, 511, 1000, 4097, 70000}, 0, lengths, 80, 9);
        for (var distance = 1; distance <= 300; distance += distance < 20 ? 1 : 37) {
            for (final var length : Arrays.copyOf(lengths, 89)) {
                for (final var room : new int[] {0, 8, 16, 64}) {
                    final var output = new byte[distance + length + room];
                    for (var i = 0; i < distance; i++) {
                        output[i] = (byte) (i + 1);
                    }
                    final var expected = output.clone();
                    for (var i = distance; i < distance + length; i++) {
                        expected[i] = expected[i - distance];
                    }
                    final var end = Matches.copy(output, distance, distance, length, distance + length + room);
                    assertEquals(distance + length, end);
                    assertArrayEquals(Arrays.copyOf(expected, distance + length),
                            Arrays.copyOf(output, distance + length),
                            "distance " + distance + " length " + length + " room " + room);
                }
            }
        }
    }

    @Test
    void testCopiesEqualAByteLoopWithNoRoomPastTheMatch() {
        final var random = new Random(7);
        for (var distance = 1; distance <= 40; distance++) {
            for (var length = 1; length <= 300; length++) {
                final var expected = new byte[64 + length];
                random.nextBytes(expected);
                final var actual = expected.clone();
                final var to = 48;
                if (to - distance < 0) {
                    continue;
                }
                for (var i = 0; i < length; i++) {
                    expected[to + i] = expected[to - distance + i];
                }
                Matches.copy(actual, to, distance, length, to + length);
                assertArrayEquals(expected, actual, "distance " + distance + ", length " + length);
            }
        }
    }

    @Test
    void testADistanceOfZeroEnds() {
        // Outside the contract, which no decoder passes; the copy must still end rather than loop forever.
        for (final var length : new int[] {5, 300}) {
            final var output = new byte[400];
            final var end = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> Matches.copy(output, 10, 0, length, 400));
            assertEquals(10 + length, end);
        }
    }
}
