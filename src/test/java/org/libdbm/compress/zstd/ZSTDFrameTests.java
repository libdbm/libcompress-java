package org.libdbm.compress.zstd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.CompressionException;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Limits;
import org.libdbm.compress.internal.XXH64;
import org.libdbm.compress.support.Corpus;
import org.libdbm.compress.support.Streaming;
import org.libdbm.compress.zstd.internal.Frame;

/** Zstd frames with raw and RLE blocks: frame header fields, checksums, skippable frames, errors and limits. */
class ZSTDFrameTests {

    private static final ZSTDCodec CODEC = new ZSTDCodec();

    /** Builds a frame: magic, descriptor, optional window byte and content size, then blocks. */
    private static final class Builder {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        Builder(final int descriptor, final int window, final long size, final int sizeBytes) {
            u32(Frame.MAGIC);
            bytes.write(descriptor);
            if (window >= 0) {
                bytes.write(window);
            }
            for (var i = 0; i < sizeBytes; i++) {
                bytes.write((int) (size >>> (8 * i)));
            }
        }

        Builder u32(final int value) {
            bytes.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
            return this;
        }

        Builder raw(final byte[] data, final boolean last) {
            header(0, data.length, last);
            bytes.writeBytes(data);
            return this;
        }

        Builder rle(final int value, final int size, final boolean last) {
            header(1, size, last);
            bytes.write(value);
            return this;
        }

        Builder header(final int type, final int size, final boolean last) {
            final var field = (last ? 1 : 0) | type << 1 | size << 3;
            bytes.write(field);
            bytes.write(field >>> 8);
            bytes.write(field >>> 16);
            return this;
        }

        byte[] bytes() {
            return bytes.toByteArray();
        }
    }

    /** A single-segment frame with a 1-byte content size. */
    private static Builder single(final int size) {
        return new Builder(0x20, -1, size, 1);
    }

    @Test
    void testDecodesTheZstdToolsRawBlockFrames() {
        assertArrayEquals(Corpus.read("random.bin"), CODEC.decompress(Corpus.fixture("zstd/random.bin.zst")).value());
        assertArrayEquals(Corpus.read("empty.txt"), CODEC.decompress(Corpus.fixture("zstd/empty.txt.zst")).value());
    }

    @Test
    void testRawAndRLEBlocksDecode() {
        final var frame = single(10).raw("abcde".getBytes(), false).rle('z', 5, true).bytes();
        assertArrayEquals("abcdezzzzz".getBytes(), CODEC.decompress(frame).value());
    }

    @Test
    void testAWindowDescriptorFrameDecodes() {
        // Window byte 0: 1KB; no content size; a 1000-byte RLE block.
        final var frame = new Builder(0x00, 0, 0, 0).rle(7, 1000, true).bytes();
        final var expected = new byte[1000];
        Arrays.fill(expected, (byte) 7);
        assertArrayEquals(expected, CODEC.decompress(frame).value());
    }

    @Test
    void testABlockLargerThanTheWindowIsRejected() {
        final var frame = new Builder(0x00, 0, 0, 0).rle(7, 1025, true).bytes();
        assertEquals(new ErrorDetails(Kind.FORMAT, "block size 1025 exceeds maximum 1024 bytes"),
                CODEC.decompress(frame).error());
    }

    @Test
    void testTheContentChecksumIsVerified() {
        final var data = "checked".getBytes();
        final var digest = (int) XXH64.hash(data, 0, data.length, 0);
        final var good = new Builder(0x24, -1, data.length, 1).raw(data, true).u32(digest).bytes();
        assertArrayEquals(data, CODEC.decompress(good).value());
        final var bad = new Builder(0x24, -1, data.length, 1).raw(data, true).u32(digest ^ 1).bytes();
        assertEquals(Kind.FORMAT, CODEC.decompress(bad).error().kind());
        final var missing = new Builder(0x24, -1, data.length, 1).raw(data, true).bytes();
        assertEquals(new ErrorDetails(Kind.FORMAT, "missing content checksum"), CODEC.decompress(missing).error());
    }

    @Test
    void testTheContentSizeMustMatch() {
        final var frame = single(9).raw("short".getBytes(), true).bytes();
        assertEquals(new ErrorDetails(Kind.FORMAT, "content size mismatch: expected 9, got 5"),
                CODEC.decompress(frame).error());
    }

    @Test
    void testADictionaryIsUnsupported() {
        final var frame = new Builder(0x21, -1, 0, 0).bytes();
        final var withId = ByteBuffer.allocate(frame.length + 2).put(frame).put((byte) 5).put((byte) 0).array();
        assertEquals(Kind.UNSUPPORTED, CODEC.decompress(withId).error().kind());
    }

    @Test
    void testSkippableAndConcatenatedFramesDecode() {
        final var first = single(3).raw("one".getBytes(), true).bytes();
        final var second = single(3).raw("two".getBytes(), true).bytes();
        final var skippable = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN).putInt(0x184D2A53).putInt(3)
                .put(new byte[3]).array();
        final var joined = ByteBuffer.allocate(first.length + second.length + skippable.length).put(first)
                .put(skippable).put(second).array();
        assertArrayEquals("onetwo".getBytes(), CODEC.decompress(joined).value());
        assertEquals(0, CODEC.decompress(skippable).value().length);
    }

    @Test
    void testStructuralErrorsAreFormatErrors() {
        assertEquals(Kind.FORMAT, CODEC.decompress(new byte[0]).error().kind());
        assertEquals(Kind.FORMAT, CODEC.decompress(new byte[] {1, 2, 3, 4, 5, 6}).error().kind());
        assertEquals(new ErrorDetails(Kind.FORMAT, "frame header descriptor reserved bit is set"),
                CODEC.decompress(new Builder(0x28, -1, 0, 1).bytes()).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "unexpected end of frame while reading block header"),
                CODEC.decompress(single(0).bytes()).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "reserved block type encountered"),
                CODEC.decompress(single(0).header(3, 0, true).bytes()).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "raw block extends beyond input"),
                CODEC.decompress(single(5).header(0, 5, true).bytes()).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "RLE block missing byte value"),
                CODEC.decompress(single(5).header(1, 5, true).bytes()).error());
    }

    @Test
    void testADeclaredSizeBeyondTheLimitIsRejectedBeforeDecoding() {
        final var frame = new Builder(0x20 | 0xC0, -1, 1L << 40, 8).bytes();
        assertEquals(new ErrorDetails(Kind.LIMIT, "decompressed size exceeds the limit of " + Limits.DEFAULT
                + " bytes"), CODEC.decompress(frame).error());
        // A corrupt declared size does not size the first buffer: it is capped at 10x the input (at least 64KB).
        assertEquals(64 * 1024, Frame.hint(frame));
        // A truncated frame claiming the maximum window fails as FORMAT immediately without allocating 128MB.
        final var spoofed = new Builder(0x20 | 0xC0, -1, ZSTDOptions.MAX_WINDOW, 8).bytes();
        assertEquals(Kind.FORMAT, CODEC.decompress(spoofed).error().kind());
    }

    @Test
    void testTheLimitIsCumulativeAcrossFrames() {
        final var frame = single(200).rle(1, 200, true).bytes();
        final var joined = ByteBuffer.allocate(frame.length * 2).put(frame).put(frame).array();
        final var limited = new ZSTDCodec(ZSTDOptions.defaults().withLimit(300));
        assertEquals(Kind.LIMIT, limited.decompress(joined).error().kind());
    }

    @Test
    void testSingleSegmentFrameRespectsWindowLimit() {
        final var frame = single(200).rle(1, 200, true).bytes();
        final var capped = new ZSTDCodec(ZSTDOptions.defaults().withLimit(1000).withWindow(100));
        // The message names the window, which the output limit (1000 bytes) does not stop.
        final var message = "frame window of 200 bytes exceeds the largest accepted window of 100 bytes";
        assertEquals(new ErrorDetails(Kind.LIMIT, message), capped.decompress(frame).error());
        final var error = assertThrows(CompressionException.class, () -> Streaming.decompress(capped, frame, 1024));
        assertEquals(new ErrorDetails(Kind.LIMIT, message), error.details());
    }
}
