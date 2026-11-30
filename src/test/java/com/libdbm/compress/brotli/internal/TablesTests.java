package com.libdbm.compress.brotli.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.internal.Malformed;

/** The Brotli tables, dictionary, word transforms and bit reader. */
class TablesTests {

    private static long crc(final byte[] bytes) {
        final var crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** Word {@code id} of {@code length} bytes after {@code transform}, as text. */
    private static String word(final int length, final int index, final int transform) {
        final var output = new byte[64];
        final var id = transform << Dictionary.BITS[length] | index;
        final var count = Dictionary.word(output, 0, length, id, output.length);
        return new String(output, 0, count, StandardCharsets.UTF_8);
    }

    @Test
    void testTheDictionaryHasItsLengthAndDigest() throws Exception {
        final var bytes = Dictionary.bytes();
        assertEquals(122_784, bytes.length);
        assertEquals("20e42eb1b511c21806d4d227d07e5dd06877d8ce7b3a817f378f313653f35c70",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertEquals(0x5136cb04L, crc(bytes), "the CRC-32 of RFC 7932 Appendix A");
        assertSame(bytes, Dictionary.bytes(), "read once");
        assertEquals(Dictionary.SIZE, Dictionary.OFFSETS[24] + 24 * (1 << Dictionary.BITS[24]));
    }

    @Test
    void testTheLookupTablesMatchTheRFCChecksums() {
        assertEquals(0x8e91efb7L, crc(Tables.LUT0));
        assertEquals(0xd01a32f4L, crc(Tables.LUT1));
        assertEquals(0x0dd7a0d6L, crc(Tables.LUT2));
    }

    @Test
    void testTheTransformTablesHave121Entries() {
        assertEquals(121, Tables.TYPES.length);
        assertEquals(121, Tables.PREFIXES.length);
        assertEquals(121, Tables.SUFFIXES.length);
    }

    @Test
    void testTheFirstTransformsOfAppendixB() {
        // The first 4-byte word is "time".
        assertEquals("time", word(4, 0, 0));
        assertEquals("time ", word(4, 0, 1));
        assertEquals(" time ", word(4, 0, 2));
        assertEquals("ime", word(4, 0, 3));
        assertEquals("Time ", word(4, 0, 4));
        assertEquals("time the ", word(4, 0, 5));
        assertEquals(" time", word(4, 0, 6));
        assertEquals("s time ", word(4, 0, 7));
        assertEquals("time of ", word(4, 0, 8));
        assertEquals("Time", word(4, 0, 9));
    }

    @Test
    void testUppercaseAllAndOmitLast() {
        assertEquals("TIME", word(4, 0, 44));
        assertEquals("tim", word(4, 0, 12));
    }

    @Test
    void testUppercasingFollowsSection8ForMultibyteCharacters() {
        // A two-byte character flips bit 5 of its second byte, a three-byte one xors 5 into its third.
        for (final var range : new int[][] {{192, 224, 1, 32}, {224, 256, 2, 5}}) {
            assertTrue(uppercased(range[0], range[1], range[2], range[3]), "a word starting in " + range[0]);
        }
    }

    /** Whether some word whose first byte is in [low, high) uppercases by xoring {@code mask} into byte {@code at}. */
    private static boolean uppercased(final int low, final int high, final int at, final int mask) {
        final var bytes = Dictionary.bytes();
        for (var length = 4; length <= 24; length++) {
            for (var index = 0; index < 1 << Dictionary.BITS[length]; index++) {
                final var start = Dictionary.OFFSETS[length] + index * length;
                final var first = bytes[start] & 0xFF;
                if (first >= low && first < high) {
                    final var output = new byte[64];
                    Dictionary.word(output, 0, length, 9 << Dictionary.BITS[length] | index, 64);
                    final var expected = Arrays.copyOfRange(bytes, start, start + length);
                    expected[at] ^= (byte) mask;
                    assertArrayEquals(expected, Arrays.copyOf(output, length), "length " + length + " index " + index);
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    void testInvalidWordsFail() {
        final var output = new byte[64];
        assertEquals("Invalid dictionary word length",
                assertThrows(Malformed.class, () -> Dictionary.word(output, 0, 3, 0, 64)).getMessage());
        assertEquals("Invalid dictionary transform",
                assertThrows(Malformed.class, () -> Dictionary.word(output, 0, 4, 121 << 10, 64)).getMessage());
        assertEquals("Dictionary word exceeds the meta-block length",
                assertThrows(Malformed.class, () -> Dictionary.word(output, 0, 4, 0, 3)).getMessage());
    }

    @Test
    void testTheBitReaderReadsLeastSignificantBitFirst() {
        final var reader = new BitReader(new byte[] {(byte) 0b1011_0101, (byte) 0xFF, 0x12, 0x34, 0x56}, 0, 5);
        assertEquals(1, reader.bit());
        assertEquals(0b10, reader.bits(2));
        assertEquals(0b1_0110, reader.bits(5));
        assertEquals(8, reader.position());
        assertEquals(0x12FF, reader.bits(16));
        assertEquals(0x4, reader.peek(4));
        reader.skip(4);
        assertEquals(0x563, reader.bits(12));
        assertTrue(reader.done());
        assertSame(BitReader.Underflow.INSTANCE, assertThrows(BitReader.Underflow.class, () -> reader.bits(1)));
        assertEquals(0, reader.peek(8), "past the end reads zeros");
    }

    @Test
    void testAlignCopyAndDiscard() {
        final var data = new byte[20];
        for (var i = 0; i < data.length; i++) {
            data[i] = (byte) (i + 1);
        }
        final var reader = new BitReader(data, 0, data.length);
        assertEquals(1, reader.bits(3));
        assertEquals(0, reader.align());
        assertEquals(2, reader.bits(8), "byte 1 after aligning");
        final var target = new byte[12];
        reader.copy(target, 0, 12);
        assertArrayEquals(Arrays.copyOfRange(data, 2, 14), target, "buffered bytes, then the rest of the input");
        reader.discard(3);
        assertEquals(18, reader.bits(8));
        assertFalse(reader.done());
        assertThrows(BitReader.Underflow.class, () -> reader.copy(new byte[4], 0, 4));
        final var short1 = new BitReader(data, 0, 4);
        assertThrows(BitReader.Underflow.class, () -> short1.discard(5));
        final var whole = new BitReader(data, 0, data.length);
        assertEquals(1, whole.bits(8));
        whole.discard(7);
        assertEquals(9, whole.bits(8), "a discard of every buffered byte");
        // Bytes whose bits differ, so a stale buffer would show.
        final var full = new BitReader(new byte[] {0x0F, 0, 0, 0, 0, 0, 0, 0, (byte) 0xF0}, 0, 9);
        assertEquals(0x0F, full.peek(8));
        full.discard(8);
        assertEquals(0xF0, full.bits(8), "a discard of a full buffer");
    }
}
