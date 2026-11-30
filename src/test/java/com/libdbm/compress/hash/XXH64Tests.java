package com.libdbm.compress.hash;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.airlift.compress.v3.xxhash.XxHash64JavaHasher;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.support.Corpus;

/** XXH64: known vectors, every length branch, agreement with aircompressor, and incremental hashing. */
class XXH64Tests {

    private static long hash(final String text) {
        final var bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        return XXH64.hash(bytes, 0, bytes.length, 0);
    }

    @Test
    void testKnownVectors() {
        assertEquals(0xEF46DB3751D8E999L, hash(""));
        assertEquals(0xD24EC4F1A98C6E5BL, hash("a"));
        assertEquals(0x44BC2CF5AD770999L, hash("abc"));
        assertEquals(0x066ED728FCEEB3BEL, hash("message digest"));
        assertEquals(0xCFE1F278FA89835CL, hash("abcdefghijklmnopqrstuvwxyz"));
    }

    @Test
    void testEveryBranchLengthMatchesTheReference() {
        final var data = new byte[1000];
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) (i * 31 + 7);
        }
        final var vectors = Map.ofEntries(Map.entry(0, 0xef46db3751d8e999L), Map.entry(1, 0xa96c7f0ce858bbb7L),
                Map.entry(3, 0x56e6957632a487f9L), Map.entry(4, 0xc60d15b1e3ff8f04L),
                Map.entry(7, 0xafbefc3d6c6f9a8eL), Map.entry(8, 0x3da5c7aa269683e0L),
                Map.entry(31, 0x4a74f3a1a39ad4a1L), Map.entry(32, 0x8d57d6a4671cc43dL),
                Map.entry(33, 0x62c9fd21ed857664L), Map.entry(63, 0x5c320a0d2707057fL),
                Map.entry(64, 0x7bbabbc45729d17eL), Map.entry(100, 0xefa0ad2d3e70c151L),
                Map.entry(1000, 0x99594f4828043d35L));
        for (final var entry : vectors.entrySet()) {
            assertEquals(entry.getValue(), XXH64.hash(data, 0, entry.getKey(), 0), "length " + entry.getKey());
        }
    }

    @Test
    void testEqualsAircompressorAcrossLengthsAndSeeds() {
        final var data = Corpus.read("canterbury/alice29.txt");
        for (final var seed : new long[] {0, 1, 0x9E3779B1L, 0x123456789ABL, -1, -0x7FFFFFFFFFFFL}) {
            for (var length = 0; length < 100; length++) {
                assertEquals(XxHash64JavaHasher.hash(data, 3, length, seed), XXH64.hash(data, 3, length, seed),
                        "length " + length + " seed " + seed);
            }
        }
    }

    @Test
    void testIncrementalEqualsOneShotForAnySplit() {
        final var data = Corpus.read("canterbury/fields.c");
        final var random = new Random(64);
        for (var trial = 0; trial < 200; trial++) {
            final var hasher = new XXH64(7);
            var position = 0;
            while (position < data.length) {
                final var count = Math.min(data.length - position, random.nextInt(70));
                hasher.update(data, position, count);
                position += count;
            }
            assertEquals(XXH64.hash(data, 0, data.length, 7), hasher.digest(), "trial " + trial);
        }
    }

    @Test
    void testARangeOutsideTheArrayIsAnError() {
        final var data = new byte[8];
        assertThrows(IndexOutOfBoundsException.class, () -> XXH64.hash(data, 4, -3, 0L));
        assertThrows(IndexOutOfBoundsException.class, () -> XXH64.hash(data, 6, 5, 0L));
        assertThrows(IndexOutOfBoundsException.class, () -> new XXH64(0L).update(data, 4, -3));
        assertThrows(IndexOutOfBoundsException.class, () -> new XXH64(0L).update(data, -1, 2));
    }
}
