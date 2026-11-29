package org.libdbm.compress.zstd.internal;

import static org.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;
import org.libdbm.compress.internal.Bits;
import org.libdbm.compress.internal.Lengths;

/**
 * The Zstd Huffman literals encoder: code lengths limited to 11 bits, one or four backward streams, and the tree
 * description as direct 4-bit weights or, past 128 symbols, FSE-compressed weights.
 */
final class HuffmanWriter {

    private static final int MAX_WEIGHT = 12;
    private static final int WEIGHT_LOG = 6;
    private static final int MAX_LENGTH = 11;

    private final int[] codes = new int[256];
    private final int[] lengths = new int[256];
    private final Lengths builder = new Lengths();
    private final int[] widths = new int[256];
    private final int[] weights = new int[256];
    private final int[] ranks = new int[MAX_LENGTH + 2];
    private final int[] starts = new int[MAX_LENGTH + 2];
    private final int[] tally = new int[MAX_WEIGHT + 1];
    private final Distribution distribution = new Distribution(MAX_WEIGHT);
    private final Coder coder = new Coder(WEIGHT_LOG, MAX_WEIGHT);
    private final Bits stream = new Bits();
    private final Bits header = new Bits();
    private int longest;
    private int log;
    private int top;

    /**
     * Estimated encoded size in bytes of {@code counts[0, highest]} using this writer's current table, or -1 if any
     * symbol in {@code counts} is missing from the table.
     *
     * @param counts the literal counts
     * @param highest the largest literal
     * @param four whether the literals are four streams: 10 bytes of jump table and padding rather than 1
     * @return the estimated byte size (including stream overhead), or -1 if incompatible
     */
    int cost(final int[] counts, final int highest, final boolean four) {
        var bits = 0L;
        for (var i = 0; i <= highest; i++) {
            final var count = counts[i];
            if (count > 0) {
                final var width = widths[i];
                if (width == 0) {
                    return -1;
                }
                bits += (long) count * width;
            }
        }
        return (int) ((bits + 7) >>> 3) + (four ? 10 : 1);
    }

    /**
     * Builds the codes for {@code counts[0, highest]}, of which at least two are positive.
     *
     * @param counts the literal counts
     * @param highest the largest literal
     */
    void build(final int[] counts, final int highest) {
        top = highest;
        Arrays.fill(codes, 0);
        Arrays.fill(widths, 0);
        builder.limited(counts, highest + 1, MAX_LENGTH, lengths);
        longest = 1;
        for (var i = 0; i <= highest; i++) {
            longest = Math.max(longest, lengths[i]);
        }
        Arrays.fill(weights, 0);
        for (var i = 0; i <= highest; i++) {
            if (lengths[i] > 0) {
                weights[i] = longest + 1 - lengths[i];
            }
        }
        log = longest;
        Arrays.fill(ranks, 0);
        for (var i = 0; i <= highest; i++) {
            if (weights[i] > 0) {
                ranks[weights[i]]++;
            }
        }
        var next = 0;
        for (var w = 1; w <= log + 1; w++) {
            starts[w] = next;
            next += ranks[w] << (w - 1);
        }
        for (var symbol = 0; symbol <= highest; symbol++) {
            final var weight = weights[symbol];
            if (weight == 0) {
                continue;
            }
            final var bits = log + 1 - weight;
            codes[symbol] = starts[weight] >> (log - bits);
            widths[symbol] = bits;
            starts[weight] += (1 << weight) >> 1;
        }
    }

    /**
     * The largest size of the streams for {@code count} literals, with their jump table.
     *
     * @param count the number of literals
     * @return the bound
     */
    int bound(final int count) {
        // The streams' 8-byte stores can reach 8 bytes past the last stream.
        return 6 + ((count * longest + 7) >> 3) + 4 + 8;
    }

    /**
     * Encodes {@code literals[0, length)} as one stream into {@code output[position]}.
     *
     * @param literals the literals
     * @param length the number of literals, at least 1
     * @param output the destination, with {@link #bound(int)} bytes of room
     * @param position the first byte written
     * @return the end of the stream, or -1 if a literal has no code
     */
    int single(final byte[] literals, final int length, final byte[] output, final int position) {
        return stream(literals, 0, length, output, position);
    }

    /**
     * Encodes {@code literals[0, length)} as four streams with a jump table into {@code output[position]}.
     *
     * @param literals the literals
     * @param length the number of literals, at least 16
     * @param output the destination, with {@link #bound(int)} bytes of room
     * @param position the first byte written
     * @return the end of the streams, or -1 if a literal has no code
     */
    int quad(final byte[] literals, final int length, final byte[] output, final int position) {
        final var segment = (length + 3) / 4;
        var offset = position + 6;
        for (var index = 0; index < 4; index++) {
            final var start = index * segment;
            final var end = index == 3 ? length : start + segment;
            final var next = stream(literals, start, end, output, offset);
            if (next < 0) {
                return -1;
            }
            if (index < 3) {
                final var size = next - offset;
                output[position + index * 2] = (byte) size;
                output[position + index * 2 + 1] = (byte) (size >> 8);
            }
            offset = next;
        }
        return offset;
    }

    private int stream(final byte[] literals, final int start, final int end, final byte[] output,
            final int offset) {
        var position = offset;
        var container = 0L;
        var count = 0;
        for (var i = end - 1; i >= start; i--) {
            final var symbol = literals[i] & 0xFF;
            final var length = widths[symbol];
            if (length == 0) {
                return -1;
            }
            container |= (long) codes[symbol] << count;
            count += length;
            if (count >= 32) {
                // Whole bytes go out in one 8-byte store; the bytes past them are rewritten by later stores.
                LONG.set(output, position, container);
                position += count >>> 3;
                container >>>= count & ~7;
                count &= 7;
            }
        }
        container |= 1L << count;
        for (var left = count + 1; left > 0; left -= 8) {
            output[position++] = (byte) container;
            container >>>= 8;
        }
        return position;
    }

    /**
     * Writes the tree description for symbols {@code [0, top)} (the last weight is implied) into {@code output}.
     *
     * @param output the destination, at least 129 bytes
     * @return the description's length, or -1 when it cannot be written (FSE weights of one value, or 128 bytes or
     *     more)
     */
    int weights(final byte[] output) {
        final var count = top;
        for (var i = 0; i < count; i++) {
            weights[i] = widths[i] > 0 ? log + 1 - widths[i] : 0;
        }
        if (count <= 128) {
            output[0] = (byte) (127 + count);
            for (var i = 0; i < count; i += 2) {
                final var second = i + 1 < count ? weights[i + 1] : 0;
                output[1 + i / 2] = (byte) (weights[i] << 4 | second);
            }
            return 1 + (count + 1) / 2;
        }
        Arrays.fill(tally, 0);
        for (var i = 0; i < count; i++) {
            tally[weights[i]]++;
        }
        var kinds = 0;
        for (final var value : tally) {
            if (value > 0) {
                kinds++;
            }
        }
        if (kinds < 2) {
            return -1;
        }
        distribution.build(tally, WEIGHT_LOG, MAX_WEIGHT);
        coder.build(distribution.normalized, distribution.log, MAX_WEIGHT);
        stream.clear();
        var first = 0;
        var second = 0;
        for (var i = count - 1; i >= count - 2; i--) {
            if ((i & 1) == 0) {
                first = coder.begin(weights[i]);
            } else {
                second = coder.begin(weights[i]);
            }
        }
        for (var i = count - 3; i >= 0; i--) {
            if ((i & 1) == 0) {
                first = coder.encode(stream, first, weights[i]);
            } else {
                second = coder.encode(stream, second, weights[i]);
            }
        }
        coder.finish(stream, second);
        coder.finish(stream, first);
        stream.write(1, 1);
        header.clear();
        distribution.describe(header);
        final var description = header.bytes();
        final var body = stream.bytes();
        final var size = header.length() + stream.length();
        if (size >= 128) {
            return -1;
        }
        output[0] = (byte) size;
        System.arraycopy(description, 0, output, 1, header.length());
        System.arraycopy(body, 0, output, 1 + header.length(), stream.length());
        return 1 + size;
    }
}
