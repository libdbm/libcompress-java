package org.libdbm.compress.zstd.internal;

import org.libdbm.compress.internal.Bits;

/**
 * An FSE compression table: the encoder's next states and per-symbol transforms for a normalized distribution.
 */
final class Coder {

    private final int[] next;
    private final int[] delta;
    private final int[] find;
    private final int[] spread;
    private final int[] cumulative;

    /** The accuracy log. */
    int log;

    /**
     * A table for up to {@code 1 << most} states and symbols up to {@code highest}.
     *
     * @param most the largest accuracy log
     * @param highest the largest symbol
     */
    Coder(final int most, final int highest) {
        final var size = 1 << most;
        this.next = new int[size];
        this.spread = new int[size];
        this.delta = new int[highest + 1];
        this.find = new int[highest + 1];
        this.cumulative = new int[highest + 2];
    }

    /**
     * Builds the table for {@code normalized[0, highest]} at accuracy {@code log}.
     *
     * @param normalized the normalized counts; -1 marks a probability below one
     * @param log the accuracy log
     * @param highest the largest symbol
     * @return this table
     */
    Coder build(final int[] normalized, final int log, final int highest) {
        this.log = log;
        final var size = 1 << log;
        var high = size - 1;
        cumulative[0] = 0;
        for (var i = 1; i <= highest + 1; i++) {
            final var count = i - 1 < normalized.length ? normalized[i - 1] : 0;
            if (count == -1) {
                cumulative[i] = cumulative[i - 1] + 1;
                spread[high--] = i - 1;
            } else {
                cumulative[i] = cumulative[i - 1] + Math.max(count, 0);
            }
        }
        final var step = (size >> 1) + (size >> 3) + 3;
        final var mask = size - 1;
        var position = 0;
        for (var symbol = 0; symbol <= highest; symbol++) {
            final var count = symbol < normalized.length && normalized[symbol] > 0 ? normalized[symbol] : 0;
            for (var i = 0; i < count; i++) {
                spread[position] = symbol;
                do {
                    position = (position + step) & mask;
                } while (position > high);
            }
        }
        for (var i = 0; i < size; i++) {
            next[cumulative[spread[i]]++] = size + i;
        }
        var total = 0;
        for (var symbol = 0; symbol <= highest; symbol++) {
            final var count = symbol < normalized.length ? normalized[symbol] : 0;
            find[symbol] = 0;
            if (count == 0) {
                delta[symbol] = ((log + 1) << 16) - size;
            } else if (count == -1 || count == 1) {
                delta[symbol] = (log << 16) - size;
                find[symbol] = total - 1;
                total++;
            } else {
                final var bits = log - (31 - Integer.numberOfLeadingZeros(count - 1));
                delta[symbol] = (bits << 16) - (count << bits);
                find[symbol] = total - count;
                total += count;
            }
        }
        return this;
    }

    /**
     * The first state, for the last symbol encoded (the first decoded).
     *
     * @param symbol the symbol
     * @return the state
     */
    int begin(final int symbol) {
        final var bits = (delta[symbol] + (1 << 15)) >> 16;
        final var base = ((bits << 16) - delta[symbol]) >> bits;
        return next[base + find[symbol]];
    }

    /**
     * Encodes {@code symbol} from {@code state}, writing the state's low bits.
     *
     * @param bits the destination
     * @param state the current state
     * @param symbol the symbol
     * @return the next state
     */
    int encode(final Bits bits, final int state, final int symbol) {
        final var width = (state + delta[symbol]) >> 16;
        bits.write(state, width);
        return next[(state >> width) + find[symbol]];
    }

    /**
     * Writes the final state.
     *
     * @param bits the destination
     * @param state the state
     */
    void finish(final Bits bits, final int state) {
        bits.write(state, log);
    }
}
