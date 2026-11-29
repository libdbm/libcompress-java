package com.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.noop.NoopCodec;

/** {@link NoopCodec}: copies, limits, size checks and the caller-array compressor and decompressor. */
class NoopCodecTests {

    private static final byte[] DATA = "hello, compression".getBytes(StandardCharsets.UTF_8);

    @Test
    void testNameAndBound() {
        final var codec = new NoopCodec();
        assertEquals("NOOP", codec.name());
        assertEquals(17, codec.bound(17));
    }

    @Test
    void testCompressReturnsAnIndependentCopy() {
        final var input = DATA.clone();
        final var output = new NoopCodec().compress(input);
        assertNotSame(input, output);
        input[0] = 'X';
        assertEquals('h', output[0]);
    }

    @Test
    void testDecompressRoundTrips() {
        final var codec = new NoopCodec();
        assertArrayEquals(DATA, codec.decompress(codec.compress(DATA)).value());
    }

    @Test
    void testEmptyInputDecodesToEmpty() {
        assertArrayEquals(new byte[0], new NoopCodec().decompress(new byte[0]).value());
    }

    @Test
    void testDecompressBeyondTheLimitIsALimitNamingIt() {
        final var error = new NoopCodec(10).decompress(new byte[11]).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals("decompressed size exceeds the limit of 10 bytes", error.message());
    }

    @Test
    void testDecompressAtTheLimitSucceeds() {
        assertEquals(10, new NoopCodec(10).decompress(new byte[10]).value().length);
    }

    @Test
    void testTheRightSizeDecodesTheSameBytes() {
        assertArrayEquals(DATA, new NoopCodec().decompress(DATA, DATA.length).value());
    }

    @Test
    void testInputLongerThanSizeIsALimit() {
        final var error = new NoopCodec().decompress(DATA, DATA.length - 1).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals("decompressed size exceeds the expected size of " + (DATA.length - 1) + " bytes",
                error.message());
    }

    @Test
    void testInputShorterThanSizeIsAFormatError() {
        final var error = new NoopCodec().decompress(DATA, DATA.length + 1).error();
        assertEquals(Kind.FORMAT, error.kind());
        assertEquals("decompressed size " + DATA.length + " != expected size " + (DATA.length + 1), error.message());
    }

    @Test
    void testASizeAboveTheLimitIsCappedByTheLimit() {
        final var error = new NoopCodec(4).decompress(DATA, DATA.length).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals("decompressed size exceeds the limit of 4 bytes", error.message());
    }

    @Test
    void testASizeNoArrayCanHoldIsALimit() {
        final var error = new NoopCodec(Limits.UNLIMITED).decompress(DATA, Integer.MAX_VALUE).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals("decompressed size exceeds the largest array of " + (Integer.MAX_VALUE - 8) + " bytes",
                error.message());
    }

    @Test
    void testANegativeSizeIsAnArgumentError() {
        assertThrows(IllegalArgumentException.class, () -> new NoopCodec().decompress(DATA, -1));
    }

    @Test
    void testANonPositiveLimitIsAnArgumentError() {
        assertThrows(IllegalArgumentException.class, () -> new NoopCodec(0));
    }

    @Test
    void testDecompressorWritesIntoTheCallersArrayAtAPosition() {
        final var output = new byte[DATA.length + 4];
        final var count = new NoopCodec().decompressor().decompress(DATA, 2, 5, output, 3, output.length - 3);
        assertEquals(5, count.value());
        assertEquals(DATA[2], output[3]);
        assertEquals(DATA[6], output[7]);
        assertEquals(0, output[8]);
    }

    @Test
    void testDecompressorBeyondTheCapacityIsALimit() {
        final var output = new byte[4];
        final var error = new NoopCodec().decompressor().decompress(DATA, 0, DATA.length, output, 0, 4).error();
        assertEquals(Kind.LIMIT, error.kind());
        assertEquals("decompressed size exceeds the limit of 4 bytes", error.message());
    }

    @Test
    void testDecompressorRejectsRangesOutsideTheArrays() {
        final var decompressor = new NoopCodec().decompressor();
        assertThrows(IndexOutOfBoundsException.class,
                () -> decompressor.decompress(DATA, 1, DATA.length, new byte[64], 0, 64));
        assertThrows(IndexOutOfBoundsException.class,
                () -> decompressor.decompress(DATA, 0, DATA.length, new byte[8], 4, 8));
    }

    @Test
    void testCompressorWritesAtAPosition() {
        final var output = new byte[DATA.length + 2];
        final var count = new NoopCodec().compressor().compress(DATA, 0, DATA.length, output, 2);
        assertEquals(DATA.length, count);
        assertEquals(DATA[0], output[2]);
    }

    @Test
    void testCompressorRejectsAnOutputSmallerThanTheBound() {
        assertThrows(IndexOutOfBoundsException.class,
                () -> new NoopCodec().compressor().compress(DATA, 0, DATA.length, new byte[DATA.length], 1));
    }
}
