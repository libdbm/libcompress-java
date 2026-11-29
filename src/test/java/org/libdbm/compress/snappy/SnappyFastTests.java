package org.libdbm.compress.snappy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Kind;
import org.libdbm.compress.Limits;
import org.libdbm.compress.internal.Malformed;
import org.libdbm.compress.internal.Varint;
import org.libdbm.compress.support.Corpus;

/**
 * The Snappy fast decode loop. The decoder takes a fast loop while far from both ends of its
 * buffers and a checked path near them. Each case is built so its elements fall in the fast loop (noise before and
 * after) and again at the end of the output (the checked path); both must agree with a byte-at-a-time decoder.
 */
class SnappyFastTests {

    private static final SnappyCodec RAW = new SnappyCodec();
    private static final byte[] BEFORE = Corpus.random(200, 5);
    private static final byte[] AFTER = Corpus.random(200, 6);

    @Test
    void testCopiesOfEveryKindOffset1To72AndLength1To64() {
        for (var offset = 1; offset <= 72; offset++) {
            for (var length = 1; length <= 64; length++) {
                agree(List.of(copy2(offset, length)), "copy2 offset=" + offset + " length=" + length);
                agree(List.of(copy4(offset, length)), "copy4 offset=" + offset + " length=" + length);
                if (length >= 4 && length <= 11) {
                    agree(List.of(copy1(offset, length)), "copy1 offset=" + offset + " length=" + length);
                }
            }
        }
    }

    @Test
    void testOverlappingCopiesRepeatTheirPatternBackToBack() {
        for (var offset = 1; offset <= 8; offset++) {
            final var elements = new ArrayList<byte[]>();
            for (var length = 1; length <= 64; length++) {
                elements.add(copy2(offset, length));
            }
            for (var length = 4; length <= 11; length++) {
                elements.add(copy1(offset, length));
            }
            agree(elements, "offset=" + offset);
        }
    }

    @Test
    void testCopiesAround64KBBack() {
        final var noise = Corpus.random(70_000, 7);
        for (final var offset : new int[] {2047, 2048, 65535, 65536, 65537, 69999}) {
            for (final var length : new int[] {1, 4, 8, 9, 63, 64}) {
                final var copies = new ArrayList<byte[]>();
                if (offset < 2048 && length >= 4 && length <= 11) {
                    copies.add(copy1(offset, length));
                }
                if (offset < 65536) {
                    copies.add(copy2(offset, length));
                }
                copies.add(copy4(offset, length));
                for (final var copy : copies) {
                    final var data = block(List.of(literal(noise), copy, literal(AFTER)), -1);
                    final var decoded = assertInstanceOf(byte[].class, outcome(data));
                    final var expected = new byte[length];
                    for (var i = 0; i < length; i++) {
                        expected[i] = noise[noise.length - offset + i % offset];
                    }
                    final var reason = "offset=" + offset + " length=" + length + " tag=" + (copy[0] & 3);
                    assertArrayEquals(expected, Arrays.copyOfRange(decoded, noise.length, noise.length + length),
                            reason);
                    assertArrayEquals((byte[]) reference(data), decoded, reason);
                }
            }
        }
    }

    @Test
    void testLiteralsOfEveryLengthEncoding() {
        for (final var length : new int[] {1, 2, 7, 8, 9, 15, 16, 17, 59, 60, 61, 64, 65, 255, 256, 257, 1000, 65535,
            65536, 65537, 70000}) {
            final var data = Corpus.random(length, length);
            agree(List.of(literal(data)), "length=" + length);
            // Each wider form the length fits: one, two, three or four bytes.
            for (var extra = 1; extra <= 4; extra++) {
                if (extra == 4 || length - 1 < 1 << (8 * extra)) {
                    agree(List.of(literal(data, extra)), "length=" + length + " extra=" + extra);
                }
            }
        }
    }

    @Test
    void testLiteralsAndCopiesInAlternation() {
        final var random = new Random(11);
        for (var round = 0; round < 50; round++) {
            agree(elements(random, 400), "round=" + round);
        }
    }

    @Test
    void testRoundTripsTheEncoderAtEverySizeTo600AndBeyond() {
        final var text = new byte[3000];
        final var pattern = "abcab cabbage ".getBytes();
        for (var i = 0; i < text.length; i++) {
            text[i] = pattern[i % pattern.length];
        }
        for (var size = 0; size <= 600; size++) {
            final var prefix = Arrays.copyOf(text, size);
            assertArrayEquals(prefix, RAW.decompress(RAW.compress(prefix)).value(), "text " + size);
            final var noise = Corpus.random(size, size);
            assertArrayEquals(noise, RAW.decompress(RAW.compress(noise)).value(), "random " + size);
        }
        for (final var size : new int[] {4096, 65536, 65537, 300_000}) {
            final var data = new byte[size / 2 * 2];
            System.arraycopy(Corpus.random(size / 2, size), 0, data, 0, size / 2);
            for (var i = 0; i < size / 2; i++) {
                data[size / 2 + i] = (byte) ((long) i * i % 251 % 9);
            }
            assertArrayEquals(data, RAW.decompress(RAW.compress(data)).value(), "mixed " + size);
        }
    }

    @Test
    void testAnOffsetBeforeTheStartFailsInTheFastLoop() {
        for (final var copy : List.of(copy1(201, 4), copy2(201, 8), copy4(201, 8))) {
            final var data = block(List.of(literal(BEFORE), copy, literal(AFTER)), -1);
            assertEquals(new ErrorDetails(Kind.FORMAT, "invalid offset: 201 at position 200"), outcome(data));
        }
        final var zero = block(List.of(literal(BEFORE), copy2(0, 8), literal(AFTER)), -1);
        assertEquals(new ErrorDetails(Kind.FORMAT, "invalid offset: 0 at position 200"), outcome(zero));
    }

    @Test
    void testADeclaredLengthTheElementsOverrunFailsAsBefore() {
        // Every declared length short of the output, so that some copy starts at each distance from the declared
        // end, with input to spare after it. A copy of 64 at offset 1 or 7 writes its last word furthest past it.
        for (final var pair : new int[][] {{100, 50}, {1, 64}, {7, 64}, {3, 58}}) {
            final var elements = new ArrayList<byte[]>();
            elements.add(literal(BEFORE));
            for (var i = 0; i < 60; i++) {
                elements.add(copy2(pair[0], pair[1]));
            }
            final var produced = 200 + 60 * pair[1];
            for (var declared = 201; declared < produced; declared++) {
                assertEquals(new ErrorDetails(Kind.FORMAT, "copy write exceeds output buffer"),
                        outcome(block(elements, declared)),
                        "offset=" + pair[0] + " length=" + pair[1] + " declared=" + declared);
            }
        }
        final var literal = block(List.of(literal(BEFORE), literal(AFTER)), 300);
        assertEquals(new ErrorDetails(Kind.FORMAT, "literal write exceeds output buffer"), outcome(literal));
        final var elements = new ArrayList<byte[]>();
        elements.add(literal(BEFORE));
        for (var i = 0; i < 60; i++) {
            elements.add(copy2(100, 50));
        }
        final var produced = 200 + 60 * 50;
        assertEquals(new ErrorDetails(Kind.FORMAT, "decompressed size mismatch: expected " + (produced + 1)
                + ", got " + produced), outcome(block(elements, produced + 1)));
    }

    @Test
    void testADeclaredLengthPastTheOutputFailsAtTheInputEnd() {
        // Short literals at or near the end of the input, far from the declared end: a literal's last word is read
        // up to 64 bytes past its tag.
        final List<List<byte[]>> tails = List.of(List.of(), List.of(copy1(1, 4)), List.of(copy2(1, 1)),
                List.of(copy2(1, 1), copy1(1, 4)));
        for (var size = 1; size <= 60; size++) {
            for (final var tail : tails) {
                final var elements = new ArrayList<byte[]>();
                elements.add(literal(BEFORE));
                elements.add(literal(Corpus.random(size, size)));
                elements.addAll(tail);
                final var produced = produced(join(elements));
                for (final var extra : new int[] {1, 8, 70, 71, 72, 200}) {
                    assertEquals(new ErrorDetails(Kind.FORMAT, "decompressed size mismatch: expected "
                            + (produced + extra) + ", got " + produced), outcome(block(elements, produced + extra)),
                            "size=" + size + " tail=" + tail.size() + " extra=" + extra);
                }
            }
        }
    }

    @Test
    void testEveryTruncationFailsAsTheByteAtATimeDecoderDoes() {
        final var mixed = new byte[6000];
        System.arraycopy(Corpus.random(3000, 3), 0, mixed, 0, 3000);
        for (var i = 0; i < 3000; i++) {
            mixed[3000 + i] = (byte) (i % 13);
        }
        for (final var data : List.of(RAW.compress(mixed), block(elements(new Random(5), 3000), -1))) {
            for (var length = 1; length < data.length; length++) {
                final var cut = Arrays.copyOf(data, length);
                same(reference(cut), outcome(cut), "length=" + length);
            }
        }
    }

    @Test
    void testCorruptBodiesFailOrDecodeAsTheByteAtATimeDecoder() {
        final var random = new Random(17);
        for (final var source : List.of(RAW.compress(Corpus.read("geo.protodata")),
                block(elements(new Random(3), 2000), -1))) {
            final var header = Varint.size(Varint.read(source, 0, source.length, 5));
            for (var round = 0; round < 400; round++) {
                final var data = source.clone();
                for (var flips = 1 + random.nextInt(4); flips > 0; flips--) {
                    data[header + random.nextInt(data.length - header)] = (byte) random.nextInt(256);
                }
                same(reference(data), outcome(data), "round=" + round);
            }
        }
    }

    /** Each element in the fast loop (noise after it) and at the end of the output, against the reference. */
    private static void agree(final List<byte[]> elements, final String reason) {
        for (final var middle : new boolean[] {true, false}) {
            final var parts = new ArrayList<byte[]>();
            parts.add(literal(BEFORE));
            parts.addAll(elements);
            if (middle) {
                parts.add(literal(AFTER));
            }
            final var data = block(parts, -1);
            final var expected = reference(data);
            assertInstanceOf(byte[].class, expected, reason);
            same(expected, outcome(data), reason + (middle ? " in the fast loop" : " at the end"));
        }
    }

    private static void same(final Object expected, final Object actual, final String reason) {
        if (expected instanceof byte[] bytes) {
            assertArrayEquals(bytes, assertInstanceOf(byte[].class, actual, reason), reason);
        } else {
            assertEquals(expected, actual, reason);
        }
    }

    /** The codec's output for {@code data}, or its error. */
    private static Object outcome(final byte[] data) {
        final var result = RAW.decompress(data);
        return result.ok() ? result.value() : result.error();
    }

    /** A block: the varint of {@code length} (the length the elements produce when negative), then the elements. */
    private static byte[] block(final List<byte[]> elements, final int length) {
        final var body = join(elements);
        final var header = new byte[5];
        final var size = Varint.write(length < 0 ? produced(body) : length, header, 0);
        final var output = new ByteArrayOutputStream();
        output.write(header, 0, size);
        output.writeBytes(body);
        return output.toByteArray();
    }

    private static byte[] join(final List<byte[]> elements) {
        final var output = new ByteArrayOutputStream();
        elements.forEach(output::writeBytes);
        return output.toByteArray();
    }

    /** The output length of a well-formed block body, read from its tags. */
    private static int produced(final byte[] body) {
        var source = 0;
        var total = 0;
        while (source < body.length) {
            final var tag = body[source] & 0xFF;
            if ((tag & 3) == 0) {
                var length = tag >> 2;
                source++;
                if (length >= 60) {
                    final var extra = length - 59;
                    length = 0;
                    for (var i = 0; i < extra; i++) {
                        length |= (body[source + i] & 0xFF) << (8 * i);
                    }
                    source += extra;
                }
                source += length + 1;
                total += length + 1;
            } else {
                total += (tag & 3) == 1 ? 4 + ((tag >> 2) & 7) : (tag >> 2) + 1;
                source += new int[] {0, 2, 3, 5}[tag & 3];
            }
        }
        return total;
    }

    private static byte[] literal(final byte[] data) {
        final var length = data.length - 1;
        return literal(data, length < 60 ? 0 : (32 - Integer.numberOfLeadingZeros(length) + 7) / 8);
    }

    /** A literal element with {@code extra} length bytes (0 for the length in the tag, 1 to 4). */
    private static byte[] literal(final byte[] data, final int extra) {
        final var length = data.length - 1;
        final var output = new ByteArrayOutputStream();
        if (extra == 0) {
            output.write(length << 2);
        } else {
            output.write((59 + extra) << 2);
            for (var i = 0; i < extra; i++) {
                output.write((length >> (8 * i)) & 0xFF);
            }
        }
        output.writeBytes(data);
        return output.toByteArray();
    }

    /** A copy with a 1-byte offset: length 4 to 11, offset below 2048. */
    private static byte[] copy1(final int offset, final int length) {
        return new byte[] {(byte) (((offset >> 8) << 5) | ((length - 4) << 2) | 1), (byte) offset};
    }

    /** A copy with a 2-byte offset: length 1 to 64. */
    private static byte[] copy2(final int offset, final int length) {
        return new byte[] {(byte) (((length - 1) << 2) | 2), (byte) offset, (byte) (offset >> 8)};
    }

    /** A copy with a 4-byte offset: length 1 to 64. */
    private static byte[] copy4(final int offset, final int length) {
        return new byte[] {(byte) (((length - 1) << 2) | 3), (byte) offset, (byte) (offset >> 8),
            (byte) (offset >> 16), (byte) (offset >> 24)};
    }

    /** Random literals and copies (offsets within what precedes them, a short one half the time), at least size. */
    private static List<byte[]> elements(final Random random, final int size) {
        final var elements = new ArrayList<byte[]>();
        elements.add(literal(Corpus.random(16, random.nextInt(99))));
        var total = 16;
        while (total < size) {
            final var kind = random.nextInt(4);
            if (kind == 0) {
                final var length = 1 + random.nextInt(random.nextBoolean() ? 8 : 80);
                elements.add(literal(Corpus.random(length, random.nextInt(1 << 20))));
                total += length;
                continue;
            }
            final var offset = 1 + random.nextInt(random.nextBoolean() ? Math.min(total, 9) : total);
            if (kind == 1 && offset < 2048) {
                final var length = 4 + random.nextInt(8);
                elements.add(copy1(offset, length));
                total += length;
            } else {
                final var length = 1 + random.nextInt(64);
                elements.add(kind == 3 ? copy4(offset, length) : copy2(offset, length));
                total += length;
            }
        }
        return elements;
    }

    /**
     * A byte-at-a-time decoder with the codec's checks, in its order and with its messages, under the default limit:
     * the output, or the error.
     */
    private static Object reference(final byte[] data) {
        if (data.length == 0) {
            return new ErrorDetails(Kind.FORMAT, "cannot decompress empty input");
        }
        final long packed;
        try {
            packed = Varint.read(data, 0, data.length, 5);
        } catch (final Malformed error) {
            return new ErrorDetails(Kind.FORMAT, "invalid Snappy length prefix: " + error.getMessage());
        }
        final var length = Varint.value(packed);
        if (length > Limits.DEFAULT) {
            return new ErrorDetails(Kind.LIMIT, "decompressed size exceeds the limit of " + Limits.DEFAULT + " bytes");
        }
        var source = Varint.size(packed);
        final var expansion = (data.length - source) * 64L / 3;
        if (length > expansion) {
            return new ErrorDetails(Kind.FORMAT, "declared length " + length + " exceeds the maximum expansion ("
                    + expansion + ") of " + (data.length - source) + " bytes");
        }
        final var output = new byte[(int) length];
        var target = 0;
        while (source < data.length) {
            final var tag = data[source] & 0xFF;
            if ((tag & 3) == 0) {
                long size = tag >> 2;
                source++;
                if (size >= 60) {
                    final var extra = (int) size - 59;
                    if (source + extra > data.length) {
                        return new ErrorDetails(Kind.FORMAT, "truncated literal length at offset " + source);
                    }
                    size = 0;
                    for (var i = 0; i < extra; i++) {
                        size |= (long) (data[source + i] & 0xFF) << (8 * i);
                    }
                    source += extra;
                }
                size++;
                if (size > data.length - source) {
                    return new ErrorDetails(Kind.FORMAT, "literal extends past end of input");
                }
                if (size > length - target) {
                    return new ErrorDetails(Kind.FORMAT, "literal write exceeds output buffer");
                }
                for (var i = 0; i < size; i++) {
                    output[target++] = data[source++];
                }
                continue;
            }
            final var width = new int[] {0, 2, 3, 5}[tag & 3];
            if (source + width > data.length) {
                return new ErrorDetails(Kind.FORMAT, "truncated copy tag at offset " + source);
            }
            final var size = (tag & 3) == 1 ? 4 + ((tag >> 2) & 7) : (tag >> 2) + 1;
            long offset = 0;
            if ((tag & 3) == 1) {
                offset = ((tag & 0xE0) << 3) | (data[source + 1] & 0xFF);
            } else {
                for (var i = 1; i < width; i++) {
                    offset |= (long) (data[source + i] & 0xFF) << (8 * (i - 1));
                }
            }
            source += width;
            if (offset == 0 || offset > target) {
                return new ErrorDetails(Kind.FORMAT, "invalid offset: " + Math.min(offset, Integer.MAX_VALUE)
                        + " at position " + target);
            }
            if (size > length - target) {
                return new ErrorDetails(Kind.FORMAT, "copy write exceeds output buffer");
            }
            for (var i = 0; i < size; i++, target++) {
                output[target] = output[(int) (target - offset)];
            }
        }
        if (target != length) {
            return new ErrorDetails(Kind.FORMAT, "decompressed size mismatch: expected " + length + ", got " + target);
        }
        return output;
    }
}
