package com.libdbm.compress.brotli.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.internal.Lengths;
import com.libdbm.compress.internal.Malformed;

/** Reading of Brotli prefix codes (simple and complex) and context maps, and rejection of invalid ones. */
class PrefixTests {

    /** A simple code's header and symbols: HSKIP 1, NSYM - 1, then the symbols. */
    private static Handmade.Bits simple(final int alphabet, final int... symbols) {
        final var writer = new Handmade.Bits();
        Handmade.simple(writer, alphabet, symbols);
        return writer;
    }

    private static int[] read(final Prefix code, final BitReader reader, final int count) {
        final var symbols = new int[count];
        for (var i = 0; i < count; i++) {
            symbols[i] = code.read(reader);
        }
        return symbols;
    }

    /** The lengths of the complex code {@code writer} holds, read after its HSKIP. */
    private static int[] complex(final Handmade.Bits writer, final int alphabet) {
        final var reader = writer.reader();
        return Prefix.lengths(reader, alphabet, reader.bits(2));
    }

    private static List<int[]> pairs(final int... values) {
        final var pairs = new ArrayList<int[]>();
        for (var i = 0; i < values.length; i += 2) {
            pairs.add(new int[] {values[i], values[i + 1]});
        }
        return pairs;
    }

    private static int[] filled(final int size, final int value) {
        final var array = new int[size];
        Arrays.fill(array, value);
        return array;
    }

    @Test
    void testReadsAOneSymbolSimpleCodeWithZeroBitSymbols() {
        final var reader = simple(256, 65).put(0x5, 3).reader();
        final var code = Prefix.read(reader, 256);
        assertArrayEquals(new int[] {65, 65}, read(code, reader, 2));
        assertEquals(0x5, reader.bits(3));
    }

    @Test
    void testReadsSimpleCodesWithTwoThreeAndFourSymbols() {
        final int[][] symbols = {{7, 3}, {9, 300, 2}, {5, 1, 700, 6}, {5, 1, 700, 6}};
        final int[] selects = {-1, -1, 0, 1};
        final int[][] lengths = {{3, 1, 7, 1}, {9, 1, 2, 2, 300, 2}, {1, 2, 5, 2, 6, 2, 700, 2},
            {5, 1, 1, 2, 6, 3, 700, 3}};
        for (var round = 0; round < symbols.length; round++) {
            // Simple codes use tree-select 0 for four symbols; write the select by hand.
            final var writer = new Handmade.Bits().put(1, 2).put(symbols[round].length - 1, 2);
            for (final var symbol : symbols[round]) {
                writer.put(symbol, 10);
            }
            if (selects[round] >= 0) {
                writer.put(selects[round], 1);
            }
            final var full = new int[704];
            for (var i = 0; i < lengths[round].length; i += 2) {
                full[lengths[round][i]] = lengths[round][i + 1];
            }
            final var order = new int[symbols[round].length * 2];
            for (var i = 0; i < symbols[round].length; i++) {
                order[i] = symbols[round][i];
                order[order.length - 1 - i] = symbols[round][i];
            }
            Handmade.symbols(writer, full, order);
            final var reader = writer.reader();
            final var code = Prefix.read(reader, 704);
            assertArrayEquals(order, read(code, reader, order.length), "round " + round);
        }
    }

    @Test
    void testRejectsADuplicateSimpleCodeSymbol() {
        assertEquals("simple prefix code has a duplicate symbol",
                assertThrows(Malformed.class, () -> Prefix.read(simple(256, 4, 9, 4).reader(), 256)).getMessage());
    }

    @Test
    void testRejectsASimpleCodeSymbolOutsideTheAlphabet() {
        assertEquals("simple prefix code symbol 30 is outside the alphabet",
                assertThrows(Malformed.class, () -> Prefix.read(simple(26, 3, 30).reader(), 26)).getMessage());
    }

    @Test
    void testReadsAComplexCodeAndDecodesWithIt() {
        final var lengths = filled(256, 8);
        final var writer = new Handmade.Bits();
        Handmade.lengths(writer, lengths);
        final var message = new int[] {'b', 'r', 'o', 't', 'l', 'i'};
        Handmade.symbols(writer, lengths, message);
        final var reader = writer.reader();
        assertArrayEquals(message, read(Prefix.read(reader, 256), reader, message.length));
    }

    @Test
    void testHonorsHSKIP2And3() {
        // Code-length symbols 8 and another at length 1 form a complete code. HSKIP 2 drops symbols 1 and 2 from the
        // order, so 8 and 3 are used; HSKIP 3 drops 1, 2 and 3, so 8 and 4 are used.
        for (final var pair : new int[][] {{2, 3}, {3, 4}}) {
            final var other = pair[1];
            final var lengthLengths = new int[18];
            lengthLengths[8] = 1;
            lengthLengths[other] = 1;
            final var count = 1 << other;
            final var symbols = new ArrayList<int[]>();
            for (var i = 0; i < count; i++) {
                symbols.add(new int[] {other, 0});
            }
            final var writer = new Handmade.Bits();
            Handmade.complex(writer, lengthLengths, symbols, pair[0]);
            final var lengths = complex(writer, 256);
            final var expected = new int[256];
            Arrays.fill(expected, 0, count, other);
            assertArrayEquals(expected, lengths, "HSKIP " + pair[0]);
        }
    }

    @Test
    void testRepeatsThePreviousLengthWithCode16() {
        // Before any length, 16 repeats the default length 8. Consecutive 16s continue the run: 5, then
        // (5 - 2) * 4 + 2 + 3 = 17, then 65, then (65 - 2) * 4 + 1 + 3 = 256. Symbol 16 is the only code-length
        // symbol, so it takes zero bits and only the extra bits are written.
        final var defaults = new Handmade.Bits();
        final var only = new int[18];
        only[16] = 1;
        Handmade.complex(defaults, only, pairs(16, 2, 16, 2, 16, 2, 16, 1), 0);
        assertArrayEquals(filled(256, 8), complex(defaults, 256));
        // A 4, then 16 (3 + 2 = 5 fours), then 16 continuing the run to (5 - 2) * 4 + 0 + 3 = 15: 16 fours.
        final var previous = new Handmade.Bits();
        final var lengthLengths = new int[18];
        lengthLengths[4] = 1;
        lengthLengths[16] = 1;
        Handmade.complex(previous, lengthLengths, pairs(4, 0, 16, 2, 16, 0), 0);
        final var expected = new int[26];
        Arrays.fill(expected, 0, 16, 4);
        assertArrayEquals(expected, complex(previous, 26));
    }

    @Test
    void testAccumulatesConsecutiveRepeatCodes() {
        // One length-2 symbol, a 17 run of zeros (7 + 3 = 10), a second 17 that continues it
        // ((10 - 2) << 3 + 5 + 3 = 72, 62 more), then three more length-2 symbols through 16.
        final var lengthLengths = new int[18];
        lengthLengths[2] = 1;
        lengthLengths[16] = 2;
        lengthLengths[17] = 2;
        final var writer = new Handmade.Bits();
        Handmade.complex(writer, lengthLengths, pairs(2, 0, 17, 7, 17, 5, 16, 0), 0);
        final var expected = new int[256];
        expected[0] = 2;
        Arrays.fill(expected, 73, 76, 2);
        assertArrayEquals(expected, complex(writer, 256));
    }

    @Test
    void testRejectsARepeatThatRunsPastTheAlphabet() {
        final var lengthLengths = new int[18];
        lengthLengths[1] = 1;
        lengthLengths[17] = 1;
        final var writer = new Handmade.Bits();
        Handmade.complex(writer, lengthLengths, pairs(1, 0, 17, 7, 17, 7), 0);
        assertEquals("code length repeat runs past the alphabet",
                assertThrows(Malformed.class, () -> complex(writer, 26)).getMessage());
    }

    @Test
    void testRejectsIncompleteAndOversubscribedComplexCodes() {
        final var incomplete = new int[256];
        incomplete[0] = 1;
        incomplete[1] = 2;
        final var over = new int[256];
        over[0] = 1;
        over[1] = 2;
        over[2] = 1;
        for (final var lengths : List.of(incomplete, over)) {
            final var writer = new Handmade.Bits();
            Handmade.lengths(writer, lengths);
            assertThrows(Malformed.class, () -> Prefix.read(writer.reader(), 256));
        }
    }

    @Test
    void testRejectsACodeLengthCodeThatIsNotComplete() {
        // Code-length symbols 1 and 2 at length 2: half the space left over.
        final var lengthLengths = new int[18];
        lengthLengths[1] = 2;
        lengthLengths[2] = 2;
        final var writer = new Handmade.Bits();
        Handmade.complex(writer, lengthLengths, pairs(1, 0), 0);
        assertEquals("code-length code is not complete",
                assertThrows(Malformed.class, () -> Prefix.read(writer.reader(), 256)).getMessage());
    }

    @Test
    void testAcceptsACodeLengthCodeWithASingleSymbol() {
        // One code-length symbol (8) at any length is read with zero bits.
        final var lengthLengths = new int[18];
        lengthLengths[8] = 3;
        final var symbols = new ArrayList<int[]>();
        for (var i = 0; i < 256; i++) {
            symbols.add(new int[] {8, 0});
        }
        final var writer = new Handmade.Bits();
        Handmade.complex(writer, lengthLengths, symbols, 0);
        assertArrayEquals(filled(256, 8), complex(writer, 256));
    }

    @Test
    void testDecodesCodesUpTo15BitsThroughSecondLevelTables() {
        final var random = new Random(7);
        for (final var alphabet : new int[] {26, 256, 704}) {
            for (var round = 0; round < 20; round++) {
                // Exponential frequencies give long codes.
                final var frequencies = new int[alphabet];
                for (var i = 0; i < alphabet; i++) {
                    frequencies[i] = random.nextInt(3) == 0 ? 0 : 1 << random.nextInt(20);
                }
                frequencies[0] = 1;
                frequencies[1] = 1;
                final var lengths = Lengths.limited(frequencies, 15);
                final var symbols = new int[500];
                for (var i = 0; i < symbols.length; i++) {
                    var symbol = random.nextInt(alphabet);
                    while (lengths[symbol] == 0) {
                        symbol = random.nextInt(alphabet);
                    }
                    symbols[i] = symbol;
                }
                final var writer = new Handmade.Bits();
                Handmade.lengths(writer, lengths);
                Handmade.symbols(writer, lengths, symbols);
                final var reader = writer.reader();
                assertArrayEquals(symbols, read(Prefix.read(reader, alphabet), reader, symbols.length),
                        "alphabet " + alphabet + " round " + round);
            }
        }
    }

    /** A context map header: no run-length codes, or {@code run} of them. */
    private static Handmade.Bits header(final int run) {
        return run == 0 ? new Handmade.Bits().put(0, 1) : new Handmade.Bits().put(1, 1).put(run - 1, 4);
    }

    @Test
    void testAContextMapExpandsZeroRuns() {
        // Two trees, RLEMAX 1: symbols 0 (a zero), 1 (a run of 2 + extra zeros) and 2-3 (trees 1-2).
        final var writer = header(1);
        Handmade.simple(writer, 4, 0, 1, 2, 3);
        final var lengths = Handmade.shape(4, 0, 1, 2, 3);
        Handmade.symbols(writer, lengths, 2);
        Handmade.symbols(writer, lengths, 1);
        writer.put(1, 1);
        Handmade.symbols(writer, lengths, 3, 0);
        writer.put(0, 1);
        assertArrayEquals(new byte[] {1, 0, 0, 0, 2, 0}, State.map(writer.reader(), 6, 3));
    }

    @Test
    void testAContextMapAppliesTheInverseMoveToFrontTransform() {
        final var writer = header(0);
        Handmade.simple(writer, 3, 0, 1, 2);
        Handmade.symbols(writer, Handmade.shape(3, 0, 1, 2), 1, 1, 0, 2);
        writer.put(1, 1);
        // Indices 1, 1, 0, 2 into the order 0, 1, 2, ... give 1, 0, 0, 2.
        assertArrayEquals(new byte[] {1, 0, 0, 2}, State.map(writer.reader(), 4, 3));
    }

    @Test
    void testRejectsAZeroRunPastTheEndOfTheMap() {
        final var writer = header(3);
        Handmade.simple(writer, 5, 0, 3);
        Handmade.symbols(writer, Handmade.shape(5, 0, 3), 0, 3);
        writer.put(0, 3);
        assertEquals("context map run is too long",
                assertThrows(Malformed.class, () -> State.map(writer.reader(), 8, 2)).getMessage());
    }
}
