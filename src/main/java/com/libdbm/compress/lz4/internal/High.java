package com.libdbm.compress.lz4.internal;

import static com.libdbm.compress.internal.Views.INT;
import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;

/**
 * The LZ4 high-compression encoder (levels 2-9): every position goes into a hash chain searched {@code 2^(level-1)}
 * candidates deep, and a match is deferred while the next position has a longer one.
 */
final class High {

    private static final int MULTIPLIER = (int) 2654435761L;
    private static final int MIN_MATCH = 4;
    private static final int MAX_OFFSET = 0xFFFF;
    private static final int HASH_LOG = 16;
    private static final int MF_LIMIT = 12;
    private static final int LAST_LITERALS = 5;

    private final int[] heads = new int[1 << HASH_LOG];
    private final int[] links = new int[MAX_OFFSET + 1];
    private byte[] input;
    private int base;
    private int size;
    private int shift;
    private int mask;
    private int depth;
    private int next;
    private int length;
    private int offset;

    /**
     * Encodes {@code input[start, end)} as one block whose matches may reach back to {@code base}. Positions are
     * counted from {@code base}, and the hash table is sized for {@code end - base} bytes.
     *
     * @param input the source
     * @param base the earliest position a match may reach, position 0
     * @param start the first byte of the block
     * @param end the end of the block and of the input the encoder sees
     * @param output the destination
     * @param position the first byte written
     * @param level the compression level, 2-9
     * @return the number of bytes written
     */
    int encode(final byte[] input, final int base, final int start, final int end, final byte[] output,
            final int position, final int level) {
        if (start == end) {
            output[position] = 0;
            return 1;
        }
        this.input = input;
        this.base = base;
        this.size = end - base;
        final var log = Math.max(8, Math.min(HASH_LOG, 32 - Integer.numberOfLeadingZeros(size - 1)));
        this.shift = 32 - log;
        this.mask = Math.min(MAX_OFFSET + 1, 1 << log) - 1;
        this.depth = 1 << (level - 1);
        Arrays.fill(heads, 0, 1 << log, -1);
        final var first = start - base;
        this.next = Math.max(0, first - MAX_OFFSET);

        var op = position;
        final var limit = size - MF_LIMIT;
        var anchor = first;
        var index = first;
        while (index <= limit) {
            if (!find(index)) {
                index++;
                continue;
            }
            var match = length;
            var distance = offset;
            while (index < limit && find(index + 1) && length > match) {
                index++;
                match = length;
                distance = offset;
            }
            final var literals = index - anchor;
            final var token = op++;
            op = Encoder.literal(output, op, token, literals);
            System.arraycopy(input, base + anchor, output, op, literals);
            op += literals;
            output[op] = (byte) distance;
            output[op + 1] = (byte) (distance >>> 8);
            op += 2;
            op = Encoder.match(output, op, token, match);
            index += match;
            anchor = index;
        }
        // Matches end 5 bytes before the end at the latest, so literals always remain.
        final var remaining = size - anchor;
        final var token = op++;
        op = Encoder.literal(output, op, token, remaining);
        System.arraycopy(input, base + anchor, output, op, remaining);
        op += remaining;
        this.input = null;
        return op - position;
    }

    /** Searches for the longest match at {@code index}, inserting every position up to it first. */
    private boolean find(final int index) {
        while (next <= index) {
            final var hash = ((int) INT.get(input, base + next) * MULTIPLIER) >>> shift;
            links[next & mask] = heads[hash];
            heads[hash] = next;
            next++;
        }
        final var bound = size - LAST_LITERALS;
        final var head = (int) INT.get(input, base + index);
        var best = MIN_MATCH - 1;
        var candidate = links[index & mask];
        for (var attempts = 0; attempts < depth && candidate >= 0 && index - candidate <= MAX_OFFSET
                && best < bound - index; attempts++) {
            if (index + best < bound && input[base + candidate + best] == input[base + index + best]
                    && (int) INT.get(input, base + candidate) == head) {
                final var extent = extend(base + index, base + candidate, bound - index);
                if (extent > best) {
                    best = extent;
                    offset = index - candidate;
                }
            }
            candidate = links[candidate & mask];
        }
        length = best;
        return best >= MIN_MATCH;
    }

    /** The match length at {@code at} against {@code from}, from the 4 bytes already compared, at most {@code most}. */
    private int extend(final int at, final int from, final int most) {
        var count = MIN_MATCH;
        while (count + 8 <= most) {
            final var difference = (long) LONG.get(input, at + count) ^ (long) LONG.get(input, from + count);
            if (difference != 0) {
                return count + (Long.numberOfTrailingZeros(difference) >>> 3);
            }
            count += 8;
        }
        while (count < most && input[at + count] == input[from + count]) {
            count++;
        }
        return count;
    }
}
