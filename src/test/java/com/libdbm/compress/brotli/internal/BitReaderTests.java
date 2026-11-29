package com.libdbm.compress.brotli.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Random;
import org.junit.jupiter.api.Test;

/** The bit reader against a reference that reads one bit at a time. */
class BitReaderTests {

    private static int reference(final byte[] data, final long position, final int width) {
        var value = 0;
        for (var i = 0; i < width; i++) {
            final var bit = position + i;
            value |= ((data[(int) (bit >>> 3)] >>> (bit & 7)) & 1) << i;
        }
        return value;
    }

    @Test
    void testReadsOfEveryWidthMatchTheReference() {
        final var random = new Random(11);
        final var data = new byte[4096];
        random.nextBytes(data);
        final var reader = new BitReader(data, 3, data.length);
        var position = 24L;
        while (position + 24 <= (long) data.length * 8) {
            final var width = random.nextInt(25);
            if (random.nextInt(4) == 0) {
                assertEquals(reference(data, position, width), reader.peek(width), "peek at " + position);
            }
            assertEquals(reference(data, position, width), reader.bits(width), "bits at " + position);
            position += width;
            assertEquals(position, reader.position());
        }
    }

    @Test
    void testCopyAndDiscardAfterReadsStayInStep() {
        final var random = new Random(13);
        final var data = new byte[2048];
        random.nextBytes(data);
        for (var round = 0; round < 200; round++) {
            final var reader = new BitReader(data, 0, data.length);
            final var skip = random.nextInt(40) * 8;
            reader.bits(Math.min(skip, 24));
            if (skip > 24) {
                reader.bits(skip - 24 > 24 ? 24 : skip - 24);
            }
            final var before = reader.position();
            reader.align();
            final var start = (int) (reader.position() >>> 3);
            final var target = new byte[100];
            reader.copy(target, 0, target.length);
            for (var i = 0; i < target.length; i++) {
                assertEquals(data[start + i], target[i], "round " + round + " byte " + i + " after bit " + before);
            }
            assertEquals(reference(data, (long) (start + 100) * 8, 13), reader.bits(13), "round " + round);
            reader.align();
            reader.discard(7);
            assertEquals(reference(data, (long) (start + 109) * 8, 16), reader.bits(16), "round " + round);
        }
    }
}
