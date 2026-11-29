package com.libdbm.compress.zstd.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * The Zstd Huffman literals decoder (RFC 8878 section 4.2.1): a table of {@code 1 << log} entries built from weights,
 * decoding one stream or four.
 */
final class Huffman {

    /** The largest table log (RFC 8878 section 4.2.1.1). */
    static final int MAX_LOG = 11;

    private final byte[] symbols = new byte[1 << MAX_LOG];
    private final byte[] widths = new byte[1 << MAX_LOG];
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
        for (var symbol = 0; symbol <= count; symbol++) {
            final var weight = symbol == count ? last : weights[symbol];
            if (weight == 0) {
                continue;
            }
            final var length = (1 << weight) >> 1;
            final var width = (byte) (log + 1 - weight);
            final var begin = ranks[weight];
            Arrays.fill(symbols, begin, begin + length, (byte) symbol);
            Arrays.fill(widths, begin, begin + length, width);
            ranks[weight] += length;
        }
    }

    private byte symbol(final BitReader reader) {
        final var index = reader.peek(log);
        reader.skip(widths[index]);
        return symbols[index];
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
        var out = at;
        final var fast = stop - 4;
        while (out < fast) {
            if (reader.load()) {
                break;
            }
            output[out] = symbol(reader);
            output[out + 1] = symbol(reader);
            output[out + 2] = symbol(reader);
            output[out + 3] = symbol(reader);
            out += 4;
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
            throw Malformed.format("invalid 4-stream jump table");
        }
        final var segment = (stop - at + 3) / 4;
        final var out2 = at + segment;
        final var out3 = out2 + segment;
        final var out4 = out3 + segment;
        first.reset(data, start1, start2);
        second.reset(data, start2, start3);
        third.reset(data, start3, start4);
        fourth.reset(data, start4, end);
        var o1 = at;
        var o2 = out2;
        var o3 = out3;
        var o4 = out4;
        final var fast = stop - 7;
        while (o4 < fast) {
            for (var i = 0; i < 4; i++) {
                output[o1 + i] = symbol(first);
                output[o2 + i] = symbol(second);
                output[o3 + i] = symbol(third);
                output[o4 + i] = symbol(fourth);
            }
            o1 += 4;
            o2 += 4;
            o3 += 4;
            o4 += 4;
            if (first.load() || second.load() || third.load() || fourth.load()) {
                break;
            }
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
