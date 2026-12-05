package com.libdbm.compress.lz4;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Limits;
import com.libdbm.compress.hash.XXH32;
import com.libdbm.compress.lz4.internal.Frame;
import com.libdbm.compress.support.Corpus;
import com.libdbm.compress.support.Fuzz;
import com.libdbm.compress.support.Tools;

/**
 * Frame decoding of {@code lz4} tool output and hand-built frames: block and declared sizes, checksums, header errors,
 * skippable and legacy frames, truncation, limits and corrupt input.
 */
class LZ4FrameTests {

    private static final LZ4Codec FRAME = new LZ4Codec();
    private static final LZ4Codec RAW = new LZ4Codec(LZ4Options.defaults().withFormat(LZ4Format.RAW));

    /** Builds a frame from its FLG and BD bytes, a declared size (or -1), raw block fields and a trailer. */
    private static final class Builder {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        Builder(final int flag, final int descriptor, final long size) {
            final var header = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN);
            header.put((byte) flag).put((byte) descriptor);
            if (size >= 0) {
                header.putLong(size);
            }
            final var descriptorBytes = Arrays.copyOf(header.array(), header.position());
            u32(0x184D2204);
            bytes.writeBytes(descriptorBytes);
            bytes.write((XXH32.hash(descriptorBytes, 0, descriptorBytes.length, 0) >>> 8) & 0xFF);
        }

        Builder u32(final int value) {
            bytes.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array());
            return this;
        }

        Builder block(final byte[] block) {
            u32(block.length);
            bytes.writeBytes(block);
            return this;
        }

        Builder stored(final byte[] data) {
            u32(data.length | 0x80000000);
            bytes.writeBytes(data);
            return this;
        }

        byte[] end() {
            u32(0);
            return bytes();
        }

        byte[] bytes() {
            return bytes.toByteArray();
        }
    }

    private static final int LINKED = 0x40;
    private static final int INDEPENDENT = 0x60;
    private static final int K64 = 4 << 4;

    @Test
    void testTheContentSizeIsWrittenOnlyForNonEmptyInput() {
        // As the reference encoder does: a declared size of 0 reads as unknown, so an empty frame leaves it out.
        final var empty = FRAME.compress(new byte[0]);
        assertEquals(0, empty[4] & 0x08, "content-size flag on an empty frame");
        assertEquals(4 + 3 + 4 + 4, empty.length, "magic, descriptor, end mark and content checksum");
        assertArrayEquals(new byte[0], FRAME.decompress(empty).value());
        assertArrayEquals(new byte[0], FRAME.decompress(empty, 0).value());
        final var data = "hello, hello, hello".getBytes();
        final var sized = FRAME.compress(data);
        assertEquals(0x08, sized[4] & 0x08, "content-size flag on a non-empty frame");
        assertEquals(data.length, ByteBuffer.wrap(sized, 6, 8).order(ByteOrder.LITTLE_ENDIAN).getLong());
        assertArrayEquals(data, FRAME.decompress(sized).value());
    }

    @Test
    void testDecodesTheLz4ToolFixtures() {
        for (final var name : List.of("artificial/aaa.txt", "artificial/alphabet.txt", "calgary/paper1",
                "canterbury/alice29.txt", "empty.txt", "html", "random.bin", "zeros.bin")) {
            final var original = Corpus.read(name);
            final var frame = Corpus.fixture("lz4/" + name + ".lz4");
            assertArrayEquals(original, FRAME.decompress(frame).value(), name);
            assertArrayEquals(original, FRAME.decompress(frame, original.length).value(), name);
        }
    }

    @Test
    void testFrameMagicIsLittleEndian() {
        assertArrayEquals(new byte[] {0x04, 0x22, 0x4D, 0x18},
                Arrays.copyOf(FRAME.compress("hello".getBytes()), 4));
    }

    @Test
    void testIndependentBlocksMayNotMatchIntoEarlierBlocks() {
        final var first = "abcdefghijklmnop".getBytes();
        // One match of 16 bytes at offset 16: valid only when blocks are linked.
        final var match = new byte[] {0x0C, 16, 0};
        final var linked = new Builder(LINKED, K64, -1).stored(first).block(match).end();
        final var expected = new byte[32];
        System.arraycopy(first, 0, expected, 0, 16);
        System.arraycopy(first, 0, expected, 16, 16);
        assertArrayEquals(expected, FRAME.decompress(linked).value());
        final var independent = new Builder(INDEPENDENT, K64, -1).stored(first).block(match).end();
        assertEquals(Kind.FORMAT, FRAME.decompress(independent).error().kind());
    }

    @Test
    void testABlockThatDecodesToExactlyTheMaximumIsAccepted() {
        final var data = new byte[64 * 1024];
        Arrays.fill(data, (byte) 'x');
        final var frame = new Builder(INDEPENDENT, K64, -1).block(RAW.compress(data)).end();
        assertArrayEquals(data, FRAME.decompress(frame).value());
    }

    @Test
    void testABlockThatDecodesPastTheMaximumIsRejected() {
        final var data = new byte[64 * 1024 + 1];
        Arrays.fill(data, (byte) 'x');
        final var frame = new Builder(INDEPENDENT, K64, -1).block(RAW.compress(data)).end();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Block decodes past the maximum block size 65536"),
                FRAME.decompress(frame).error());
    }

    @Test
    void testABlockFieldLargerThanTheMaximumIsRejected() {
        final var frame = new Builder(INDEPENDENT, K64, -1).u32(65537).end();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Block size 65537 exceeds maximum 65536"),
                FRAME.decompress(frame).error());
    }

    @Test
    void testAZeroSizeBlockIsTheEndMark() {
        assertEquals(0, FRAME.decompress(new Builder(INDEPENDENT, K64, -1).end()).value().length);
    }

    @Test
    void testEmptyInputIsRejected() {
        assertEquals(new ErrorDetails(Kind.FORMAT, "Empty LZ4 input"), FRAME.decompress(new byte[0]).error());
    }

    @Test
    void testTheLimitIsEnforced() {
        final var data = new byte[10_000];
        final var frame = new Builder(INDEPENDENT, K64, -1).block(RAW.compress(data)).end();
        final var limited = new LZ4Codec(LZ4Options.defaults().withLimit(100));
        assertEquals(Kind.LIMIT, limited.decompress(frame).error().kind());
    }

    @Test
    void testADeclaredSizeBeyondTheLimitIsRejectedBeforeDecoding() {
        final var frame = new Builder(INDEPENDENT | 0x08, K64, 1L << 40).end();
        assertEquals(new ErrorDetails(Kind.LIMIT, "Decompressed size exceeds the limit of " + Limits.DEFAULT
                + " bytes"), FRAME.decompress(frame).error());
        // A truncated frame claiming Limits.DEFAULT fails as FORMAT immediately without allocating 256MB.
        final var spoofed = new Builder(INDEPENDENT | 0x08, K64, Limits.DEFAULT).end();
        assertEquals(Kind.FORMAT, FRAME.decompress(spoofed).error().kind());
    }

    @Test
    void testADeclaredSizeDoesNotSizeTheFirstBufferBeyondTwoBlocks() {
        // A corrupt header must not force a large allocation before decoding rejects it.
        assertEquals(128 * 1024, Frame.hint(new Builder(INDEPENDENT | 0x08, K64, 1L << 40).end()));
        assertEquals(256, Frame.hint(new Builder(INDEPENDENT | 0x08, K64, 3).end()));
        assertEquals(1024, Frame.hint(new Builder(INDEPENDENT, K64, -1).end()));
    }

    @Test
    void testWrittenFramesDeclareTheirSizeSoTheFirstBufferFits() {
        for (final var length : new int[] {1, 1000, 1 << 20}) {
            final var data = new byte[length];
            final var frame = FRAME.compress(data);
            final var header = Frame.header(frame, 0, frame.length);
            assertEquals(length, header.size(), "length " + length);
            // Zeros compress far more than 4 times, past the guess for a frame without a size.
            assertEquals(Math.max(256, length), Frame.hint(frame), "length " + length);
            assertArrayEquals(data, FRAME.decompress(frame).value(), "length " + length);
        }
        assertArrayEquals(new byte[0], FRAME.decompress(FRAME.compress(new byte[0])).value());
    }

    @Test
    void testADeclaredSizeOfZeroMeansUnknown() throws IOException {
        // The reference decoder treats a content size of 0 as not given, so the frame's blocks decide its size.
        final var data = "declared".getBytes();
        final var frame = new Builder(INDEPENDENT | 0x08, K64, 0).stored(data).end();
        assertArrayEquals(data, FRAME.decompress(frame).value());
        assertArrayEquals(data, FRAME.input(new ByteArrayInputStream(frame)).readAllBytes());
        assertArrayEquals(new byte[0], FRAME.decompress(new Builder(INDEPENDENT | 0x08, K64, 0).end()).value());
    }

    @Test
    void testADeclaredSizeMustMatch() {
        final var data = "declared".getBytes();
        final var frame = new Builder(INDEPENDENT | 0x08, K64, data.length + 1).stored(data).end();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Decompressed size 8 != expected 9"),
                FRAME.decompress(frame).error());
        assertArrayEquals(data, FRAME.decompress(new Builder(INDEPENDENT | 0x08, K64, data.length).stored(data)
                .end()).value());
    }

    @Test
    void testChecksumsAreVerified() {
        final var data = Corpus.read("canterbury/fields.c");
        final var digest = XXH32.hash(data, 0, data.length, 0);
        final var good = new Builder(INDEPENDENT | 0x04, K64, -1).stored(data).end();
        assertArrayEquals(data, FRAME.decompress(new Builder(INDEPENDENT | 0x04, K64, -1).stored(data).u32(0)
                .u32(digest).bytes()).value());
        final var bad = ByteBuffer.allocate(good.length + 4).put(good).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(digest + 1).array();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Content checksum mismatch"), FRAME.decompress(bad).error());
        final var block = new Builder(INDEPENDENT | 0x10, K64, -1).stored(data)
                .u32(XXH32.hash(data, 0, data.length, 0) ^ 1).end();
        assertEquals(new ErrorDetails(Kind.FORMAT, "Block checksum mismatch"), FRAME.decompress(block).error());
    }

    @Test
    void testHeaderErrors() {
        assertEquals(Kind.FORMAT, FRAME.decompress(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}).error().kind());
        assertEquals(Kind.FORMAT, FRAME.decompress(new Builder(0x80, K64, -1).end()).error().kind());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Reserved bit set in LZ4 FLG byte"),
                FRAME.decompress(new Builder(INDEPENDENT | 0x02, K64, -1).end()).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Reserved bits set in LZ4 BD byte"),
                FRAME.decompress(new Builder(INDEPENDENT, K64 | 0x01, -1).end()).error());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Unsupported block size code: 3"),
                FRAME.decompress(new Builder(INDEPENDENT, 3 << 4, -1).end()).error());
        final var frame = new Builder(INDEPENDENT, K64, -1).end();
        frame[6] ^= 1;
        assertEquals(new ErrorDetails(Kind.FORMAT, "Invalid LZ4 header checksum"), FRAME.decompress(frame).error());
    }

    @Test
    void testAFlippedDictionaryFlagFailsTheHeaderChecksum() {
        final var frame = FRAME.compress(Corpus.read("canterbury/fields.c"));
        frame[4] ^= 0x01;
        assertEquals(new ErrorDetails(Kind.FORMAT, "Invalid LZ4 header checksum"), FRAME.decompress(frame).error());
    }

    @Test
    void testAFrameWithADictionaryIsUnsupported() {
        final var descriptor = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).put((byte) (INDEPENDENT | 0x01))
                .put((byte) K64).putInt(7).array();
        final var frame = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN).putInt(0x184D2204).put(descriptor)
                .put((byte) (XXH32.hash(descriptor, 0, descriptor.length, 0) >>> 8)).putInt(0).array();
        assertEquals(new ErrorDetails(Kind.UNSUPPORTED, "External dictionaries are not supported"),
                FRAME.decompress(frame).error());
    }

    @Test
    void testEachCorruptedMagicByteIsRejected() {
        final var frame = FRAME.compress(Corpus.read("canterbury/fields.c"));
        for (var i = 0; i < 4; i++) {
            final var copy = frame.clone();
            copy[i] ^= (byte) 0xFF;
            assertEquals(Kind.FORMAT, FRAME.decompress(copy).error().kind(), "byte " + i);
        }
    }

    @Test
    void testSkippableFramesAreSkippedAndLegacyFramesAreUnsupported() {
        final var data = "skip me".getBytes();
        final var frame = new Builder(INDEPENDENT, K64, -1).stored(data).end();
        final var skippable = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putInt(0x184D2A5F).putInt(4)
                .putInt(0xDEADBEEF).array();
        final var joined = ByteBuffer.allocate(frame.length * 2 + skippable.length).put(frame).put(skippable)
                .put(frame).array();
        assertArrayEquals("skip meskip me".getBytes(), FRAME.decompress(joined).value());
        assertEquals(new ErrorDetails(Kind.FORMAT, "Unexpected end of input"),
                FRAME.decompress(Arrays.copyOf(skippable, 10)).error());
        final var legacy = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0x184C2102).putInt(0).array();
        assertEquals(new ErrorDetails(Kind.UNSUPPORTED, "Legacy LZ4 frame format is not supported"),
                FRAME.decompress(legacy).error());
    }

    @Test
    void testTruncationsAreRejected() {
        final var frame = FRAME.compress(Corpus.read("canterbury/alice29.txt"));
        for (final var cut : new int[] {1, 4, 6, 7, 10, frame.length / 2, frame.length - 4, frame.length - 1}) {
            assertTrue(!FRAME.decompress(Arrays.copyOf(frame, cut)).ok(), "cut " + cut);
        }
    }

    @Test
    void testCorruptFramesNeverThrow() {
        final var inputs = List.of(Corpus.read("canterbury/alice29.txt"), Corpus.random(3000), new byte[0],
                new byte[70_000]);
        Fuzz.check(FRAME, Limits.DEFAULT, Fuzz.samples(new LZ4Codec(LZ4Options.defaults().withBlock(64 * 1024)),
                inputs));
    }

    @Test
    @Tag("interop")
    void testDecodesTheLz4ToolAtEveryLevelAndBlockOption() {
        Tools.require("lz4");
        final var original = Corpus.read("large/E.coli");
        for (final var options : List.of(List.of("-1"), List.of("-9"), List.of("-1", "-B4"), List.of("-1", "-B5"),
                List.of("-1", "-B6", "-BD"), List.of("-3", "-B4", "-BD", "-BX"), List.of("-1", "--content-size"),
                List.of("-1", "--no-frame-crc"))) {
            final var command = new ArrayList<>(List.of("lz4", "-c"));
            command.addAll(options);
            final var frame = Tools.run(original, command.toArray(String[]::new));
            assertArrayEquals(original, FRAME.decompress(frame).value(), options.toString());
        }
    }
}
