package com.libdbm.compress.zstd.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.internal.Malformed;

/** The Zstd entropy decoders on hand-built inputs: the backward bit reader, FSE tables, Huffman tables, literals. */
class EntropyTests {

    @Test
    void testTheBackwardReaderReadsFromTheSentinelDown() {
        // 0b1_0110_101: sentinel at bit 7, then the bits 0110101 from the top down.
        final var reader = new BitReader();
        reader.reset(new byte[] {(byte) 0b10110101}, 0, 1);
        assertEquals(0b011, reader.read(3));
        assertEquals(0b0101, reader.read(4));
        reader.finish();
    }

    @Test
    void testTheBackwardReaderRequiresExactConsumption() {
        final var reader = new BitReader();
        reader.reset(new byte[] {(byte) 0b10110101}, 0, 1);
        reader.read(3);
        assertThrows(Malformed.class, reader::finish);
        assertThrows(Malformed.class, () -> new BitReader().reset(new byte[] {0}, 0, 1));
        assertThrows(Malformed.class, () -> new BitReader().reset(new byte[] {1}, 1, 1));
    }

    @Test
    void testTheBackwardReaderReloadsAcrossLongStreams() {
        final var data = new byte[20];
        Arrays.fill(data, (byte) 0xA5);
        data[19] = 1;
        final var reader = new BitReader();
        reader.reset(data, 0, 20);
        var bits = 0;
        while (bits < 19 * 8) {
            final var count = Math.min(8, 19 * 8 - bits);
            assertEquals(0xA5 >>> (8 - count), reader.read(count), "at bit " + bits);
            bits += count;
            reader.load();
        }
        reader.finish();
    }

    @Test
    void testThePredefinedLiteralLengthTableMatchesTheRFC() {
        final int[] counts = {4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1,
            1, 1, -1, -1, -1, -1};
        final var table = new FSE(6, 36);
        table.build(counts, 36, 6);
        // RFC 8878 appendix A: states 0-2 of the literal length table.
        assertArrayEquals(new int[] {0, 0, 1}, Arrays.copyOf(table.symbols, 3));
        assertArrayEquals(new int[] {4, 4, 5}, Arrays.copyOf(table.bits, 3));
        assertArrayEquals(new int[] {0, 16, 32}, Arrays.copyOf(table.baselines, 3));
        // The probability-below-one symbols take the last states with a full-width read.
        assertEquals(32, table.symbols[63]);
        assertEquals(6, table.bits[63]);
    }

    @Test
    void testHuffmanWeightsMustDescribeACompleteCode() {
        final var huffman = new Huffman();
        assertThrows(Malformed.class, () -> huffman.build(new int[] {0, 0}, 2));
        assertThrows(Malformed.class, () -> huffman.build(new int[] {12}, 1));
        assertThrows(Malformed.class, () -> huffman.build(new int[] {13}, 1));
        // Weights 2, 1, 1: total 2 + 1 + 1 = 4 of 8, so the implied last weight is 3.
        huffman.build(new int[] {2, 1, 1}, 3);
        // Weights 1, 1, 1: total 3 of 4, rest 1, so the last symbol has weight 1.
        huffman.build(new int[] {1, 1, 1}, 3);
        // Weights 2 and 1: total 3, rest 1 of 4.
        huffman.build(new int[] {2, 1}, 2);
        // Weights 3 and 1: total 5 of 8, so the rest, 3, is not a power of two and no last weight completes the code.
        assertThrows(Malformed.class, () -> huffman.build(new int[] {3, 1}, 2));
    }

    @Test
    void testHuffmanWeightsNeedAnEvenCountOfWeightOneSymbols() {
        final var huffman = new Huffman();
        // Weights 2 and 2: total 4 of 8, so the implied last weight is 3 and no symbol has weight 1. The code is
        // complete, but RFC 8878 requires at least two weight-1 symbols, an even number of them.
        final var error = assertThrows(Malformed.class, () -> huffman.build(new int[] {2, 2}, 2));
        assertEquals("Huffman: 0 symbols of weight 1, which must be even and at least 2", error.getMessage());
        // Weights 2, 1 and 1: total 4 of 8, last weight 3, two weight-1 symbols.
        huffman.build(new int[] {2, 1, 1}, 3);
    }

    @Test
    void testAnFSEZeroRunPastTheAlphabetFailsWhereItPassesIt() {
        // Accuracy log 5 (low nibble 0), symbol 0 count = 0 (5 bits = 1: high nibble 1 + bit 0 of byte 1 = 0), then 1s:
        // a zero run that repeats past the 12-symbol alphabet long before the input ends.
        final var data = new byte[1024];
        Arrays.fill(data, (byte) 0xFF);
        data[0] = 0x10;
        data[1] = (byte) 0xFE;
        final var error = assertThrows(Malformed.class, () -> FSE.counts(data, 0, data.length, new int[12], 11, 6));
        assertEquals("zero run exceeds symbol capacity", error.getMessage());
    }

    @Test
    void testRawAndRLELiteralSectionsDecode() {
        final var literals = new Literals();
        // Raw, 1-byte header: size 5 in the top five bits.
        final var raw = new byte[] {(byte) (5 << 3), 'h', 'e', 'l', 'l', 'o', 99};
        assertEquals(6, literals.decode(raw, 0, raw.length));
        assertEquals("hello", new String(literals.bytes, literals.start, literals.length));
        // RLE, 1-byte header: type 1, size 4.
        final var rle = new byte[] {(byte) (4 << 3 | 1), 'z'};
        assertEquals(2, literals.decode(rle, 0, rle.length));
        assertEquals("zzzz", new String(literals.bytes, literals.start, literals.length));
        assertThrows(Malformed.class, () -> literals.decode(new byte[] {(byte) (9 << 3), 1, 2}, 0, 3));
        // A treeless section before any tree.
        assertThrows(Malformed.class, () -> literals.decode(new byte[] {3, 0x10, 0, 1, 2, 3}, 0, 6));
    }
}
