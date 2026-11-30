package com.libdbm.compress.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.airlift.compress.v3.xxhash.XxHash32JavaHasher;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.support.Corpus;

/** XXH32: known vectors, seeds, agreement with aircompressor, and incremental hashing. */
class XXH32Tests {

    private static int hash(final String text, final int seed) {
        final var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        return XXH32.hash(bytes, 0, bytes.length, seed);
    }

    @Test
    void testKnownVectors() {
        assertEquals(0x02CC5D05, hash("", 0));
        assertEquals(0x550D7456, hash("a", 0));
        assertEquals(0x10659A4D, hash("A", 0));
        assertEquals(0x32D153FF, hash("abc", 0));
        assertEquals(0x7C948494, hash("message digest", 0));
        assertEquals(0x63A14D5F, hash("abcdefghijklmnopqrstuvwxyz", 0));
        assertEquals(0x0BD69788, hash("Hello World!", 0));
    }

    @Test
    void testSeedsGiveDifferentHashes() {
        assertNotEquals(hash("A", 0), hash("A", 1));
        assertNotEquals(hash("test", 42), hash("test", 0xDEADBEEF));
    }

    @Test
    void testEqualsAircompressorAcrossLengthsAndSeeds() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var seed : new int[] {0, 1, 0xDEADBEEF}) {
            for (var length = 0; length < 100; length++) {
                assertEquals(XxHash32JavaHasher.hash(data, 7, length, seed), XXH32.hash(data, 7, length, seed),
                        "length " + length + " seed " + seed);
            }
            assertEquals(XxHash32JavaHasher.hash(data, 0, data.length, seed), XXH32.hash(data, 0, data.length, seed));
        }
    }

    @Test
    void testIncrementalEqualsOneShotForAnySplit() {
        final var data = Corpus.read("canterbury/fields.c");
        final var random = new Random(3);
        for (var trial = 0; trial < 200; trial++) {
            final var hasher = new XXH32(trial);
            var position = 0;
            while (position < data.length) {
                final var count = Math.min(data.length - position, random.nextInt(40));
                hasher.update(data, position, count);
                position += count;
            }
            assertEquals(XXH32.hash(data, 0, data.length, trial), hasher.digest(), "trial " + trial);
        }
    }

    @Test
    void testDigestMidwayDoesNotDisturbTheHash() {
        final var data = Corpus.random(100);
        final var hasher = new XXH32(0);
        hasher.update(data, 0, 37);
        assertEquals(XXH32.hash(data, 0, 37, 0), hasher.digest());
        hasher.update(data, 37, 63);
        assertEquals(XXH32.hash(data, 0, 100, 0), hasher.digest());
    }

    @Test
    void testARangeOutsideTheArrayIsAnError() {
        final var data = new byte[8];
        assertThrows(IndexOutOfBoundsException.class, () -> XXH32.hash(data, 4, -3, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> XXH32.hash(data, 6, 5, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> new XXH32(0).update(data, 4, -3));
        assertThrows(IndexOutOfBoundsException.class, () -> new XXH32(0).update(data, -1, 2));
    }
}
