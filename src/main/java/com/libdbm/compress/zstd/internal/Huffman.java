package com.libdbm.compress.zstd.internal;

import static com.libdbm.compress.internal.Views.INT;
import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * The Zstd Huffman literals decoder (RFC 8878 section 4.2.1): a table of {@code 1 << log} entries built from weights,
 * decoding one stream or four.
 *
 * <p>Each table entry packs {@code (symbol << 8) | width} with {@code width} in bits 0-3 (1-11) and bits 4-7 always
 * zero, so shifting the bit window left by {@code entry} needs no mask and a single lookup yields both the byte and
 * its bit width.
 */
final class Huffman {

    /** The largest table log (RFC 8878 section 4.2.1.1). */
    static final int MAX_LOG = 11;

    private static final int TABLE_MASK = (1 << MAX_LOG) - 1;

    private final int[] table = new int[1 << MAX_LOG];
    private final int[] ranks = new int[MAX_LOG + 2];
    private final BitReader first = new BitReader();
    private final BitReader second = new BitReader();
    private final BitReader third = new BitReader();
    private final BitReader fourth = new BitReader();
    private int log;

    /**
     * Builds the table from the weights of symbols {@code [0, count)}; the last symbol's weight is implied.
     *
     * @param weights the weights
     * @param count the number of weights
     * @throws Malformed for weights that describe no valid code
     */
    void build(final int[] weights, final int count) {
        Arrays.fill(ranks, 0);
        var total = 0;
        for (var i = 0; i < count; i++) {
            final var weight = weights[i];
            if (weight > MAX_LOG) {
                throw Malformed.format("Huffman weight " + weight + " exceeds " + MAX_LOG);
            }
            if (weight > 0) {
                ranks[weight]++;
                total += (1 << weight) >> 1;
            }
        }
        if (total == 0) {
            throw Malformed.format("Huffman: no symbols");
        }
        log = 31 - Integer.numberOfLeadingZeros(total) + 1;
        if (log > MAX_LOG) {
            throw Malformed.format("Huffman tableLog too large: " + log);
        }
        final var size = 1 << log;
        final var rest = size - total;
        if ((rest & (rest - 1)) != 0) {
            throw Malformed.format("Huffman rest is not power of 2: " + rest);
        }
        final var last = 31 - Integer.numberOfLeadingZeros(rest) + 1;
        ranks[last]++;
        if (ranks[1] < 2 || (ranks[1] & 1) != 0) {
            throw Malformed.format("Huffman: " + ranks[1] + " symbols of weight 1, which must be even and at least 2");
        }
        var next = 0;
        for (var i = 1; i <= log + 1; i++) {
            final var begin = next;
            next += ranks[i] << (i - 1);
            ranks[i] = begin;
        }
        final var entries = table;
        for (var symbol = 0; symbol <= count; symbol++) {
            final var weight = symbol == count ? last : weights[symbol];
            if (weight == 0) {
                continue;
            }
            final var length = (1 << weight) >> 1;
            final var entry = (symbol << 8) | (log + 1 - weight);
            final var begin = ranks[weight];
            Arrays.fill(entries, begin, begin + length, entry);
            ranks[weight] += length;
        }
    }

    private byte symbol(final BitReader reader) {
        final var entry = table[reader.peek(log) & TABLE_MASK];
        reader.skip(entry & 0xF);
        return (byte) (entry >>> 8);
    }

    /**
     * Decodes one stream {@code data[start, end)} into {@code output[at, stop)}.
     *
     * @param data the input
     * @param start the first byte of the stream
     * @param end the end of the stream
     * @param output the literals
     * @param at the first literal
     * @param stop the end of the literals
     */
    void single(final byte[] data, final int start, final int end, final byte[] output, final int at,
            final int stop) {
        final var reader = first;
        reader.reset(data, start, end);
        final var entries = table;
        final var shift = 64 - log;
        final var floor = start + 8;
        var p = reader.current();
        var c = reader.consumed();
        var out = at;
        final var fast = stop - 4;
        // Each iteration reloads when p >= start + 8 (c <= 7 + 44 = 51, so c >>> 3 <= 6 and p stays >= start + 2)
        // and decodes 4 symbols (<= 44 bits, leaving >= 13 >= 11 bits before the 4th symbol).
        while (out <= fast && p >= floor) {
            p -= c >>> 3;
            c &= 7;
            var b = (long) LONG.get(data, p) << c;
            final var e0 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e0;
            final var e1 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e1;
            final var e2 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e2;
            final var e3 = entries[(int) (b >>> shift) & TABLE_MASK];
            // Bits 4-7 of each entry are 0 and 4 * 11 = 44 < 256, so summing entries accumulates the 4 widths with no carry.
            c += (e0 + e1 + e2 + e3) & 0xFF;
            INT.set(output, out, (e0 >>> 8) | (e1 & 0xFF00) | ((e2 & 0xFF00) << 8) | ((e3 & 0xFF00) << 16));
            out += 4;
        }
        if (out > at) {
            reader.set(p, c, (long) LONG.get(data, p));
        }
        tail(reader, output, out, stop);
        reader.finish();
    }

    /**
     * Decodes four streams, whose sizes the 6-byte jump table at {@code data[start]} gives, into
     * {@code output[at, stop)}.
     *
     * @param data the input
     * @param start the first byte of the jump table
     * @param end the end of the fourth stream
     * @param output the literals
     * @param at the first literal
     * @param stop the end of the literals
     */
    void quad(final byte[] data, final int start, final int end, final byte[] output, final int at,
            final int stop) {
        if (end - start < 10) {
            throw Malformed.format("4-stream Huffman data too short");
        }
        final var start1 = start + 6;
        final var start2 = start1 + ((data[start] & 0xFF) | (data[start + 1] & 0xFF) << 8);
        final var start3 = start2 + ((data[start + 2] & 0xFF) | (data[start + 3] & 0xFF) << 8);
        final var start4 = start3 + ((data[start + 4] & 0xFF) | (data[start + 5] & 0xFF) << 8);
        if (start1 >= start2 || start2 >= start3 || start3 >= start4 || start4 > end) {
            throw Malformed.format("Invalid 4-stream jump table");
        }
        final var segment = (stop - at + 3) / 4;
        final var out2 = at + segment;
        final var out3 = out2 + segment;
        final var out4 = out3 + segment;
        first.reset(data, start1, start2);
        second.reset(data, start2, start3);
        third.reset(data, start3, start4);
        fourth.reset(data, start4, end);
        final var entries = table;
        final var shift = 64 - log;
        final var f1 = start1 + 8;
        final var f2 = start2 + 8;
        final var f3 = start3 + 8;
        final var f4 = start4 + 8;
        var p1 = first.current();
        var c1 = first.consumed();
        var p2 = second.current();
        var c2 = second.consumed();
        var p3 = third.current();
        var c3 = third.consumed();
        var p4 = fourth.current();
        var c4 = fourth.consumed();
        var o1 = at;
        var o2 = out2;
        var o3 = out3;
        var o4 = out4;
        final var fast = stop - 4;
        // All four streams run in locals with maskless shifts (bits 4-7 of every entry are 0) and 4-byte packed
        // stores. Running each stream's 4-symbol block sequentially keeps live registers well within CPU registers
        // (avoiding spills) while out-of-order execution overlaps the four independent streams. Guarding
        // p_k >= start_k + 8 keeps every reload (c_k >>> 3 <= 6) in bounds with no overflow check.
        while (o4 <= fast && p1 >= f1 && p2 >= f2 && p3 >= f3 && p4 >= f4) {
            p1 -= c1 >>> 3;
            c1 &= 7;
            var b = (long) LONG.get(data, p1) << c1;
            var e0 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e0;
            var e1 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e1;
            var e2 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e2;
            var e3 = entries[(int) (b >>> shift) & TABLE_MASK];
            c1 += (e0 + e1 + e2 + e3) & 0xFF;
            INT.set(output, o1, (e0 >>> 8) | (e1 & 0xFF00) | ((e2 & 0xFF00) << 8) | ((e3 & 0xFF00) << 16));
            o1 += 4;

            p2 -= c2 >>> 3;
            c2 &= 7;
            b = (long) LONG.get(data, p2) << c2;
            e0 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e0;
            e1 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e1;
            e2 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e2;
            e3 = entries[(int) (b >>> shift) & TABLE_MASK];
            c2 += (e0 + e1 + e2 + e3) & 0xFF;
            INT.set(output, o2, (e0 >>> 8) | (e1 & 0xFF00) | ((e2 & 0xFF00) << 8) | ((e3 & 0xFF00) << 16));
            o2 += 4;

            p3 -= c3 >>> 3;
            c3 &= 7;
            b = (long) LONG.get(data, p3) << c3;
            e0 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e0;
            e1 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e1;
            e2 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e2;
            e3 = entries[(int) (b >>> shift) & TABLE_MASK];
            c3 += (e0 + e1 + e2 + e3) & 0xFF;
            INT.set(output, o3, (e0 >>> 8) | (e1 & 0xFF00) | ((e2 & 0xFF00) << 8) | ((e3 & 0xFF00) << 16));
            o3 += 4;

            p4 -= c4 >>> 3;
            c4 &= 7;
            b = (long) LONG.get(data, p4) << c4;
            e0 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e0;
            e1 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e1;
            e2 = entries[(int) (b >>> shift) & TABLE_MASK];
            b <<= e2;
            e3 = entries[(int) (b >>> shift) & TABLE_MASK];
            c4 += (e0 + e1 + e2 + e3) & 0xFF;
            INT.set(output, o4, (e0 >>> 8) | (e1 & 0xFF00) | ((e2 & 0xFF00) << 8) | ((e3 & 0xFF00) << 16));
            o4 += 4;
        }
        if (o1 > at) {
            first.set(p1, c1, (long) LONG.get(data, p1));
            second.set(p2, c2, (long) LONG.get(data, p2));
            third.set(p3, c3, (long) LONG.get(data, p3));
            fourth.set(p4, c4, (long) LONG.get(data, p4));
        }
        tail(first, output, o1, out2);
        tail(second, output, o2, out3);
        tail(third, output, o3, out4);
        tail(fourth, output, o4, stop);
        first.finish();
        second.finish();
        third.finish();
        fourth.finish();
    }

    private void tail(final BitReader reader, final byte[] output, final int at, final int stop) {
        var out = at;
        while (out < stop) {
            if (reader.load()) {
                break;
            }
            output[out++] = symbol(reader);
        }
        while (out < stop) {
            output[out++] = symbol(reader);
        }
    }
}
