package com.libdbm.compress.zstd.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Bits;

/**
 * Symbol statistics and normalized FSE distributions for the encoder: whether a sequence code uses the predefined, RLE
 * or a custom table, the custom table's normalized counts, and their description.
 */
final class Distribution {

    private static final double LN2 = Math.log(2);

    /** The count of each symbol. */
    final int[] counts;

    /** The number of symbols counted. */
    int total;

    /** The number of distinct symbols. */
    int distinct;

    /** The normalized counts of a custom table. */
    final int[] normalized;

    /** The custom table's accuracy log. */
    int log;

    private final int highest;

    /**
     * Statistics for symbols up to {@code highest}.
     *
     * @param highest the largest symbol
     */
    Distribution(final int highest) {
        this.highest = highest;
        this.counts = new int[highest + 1];
        this.normalized = new int[highest + 1];
    }

    /**
     * Counts {@code symbols[0, length)}, each at most the largest symbol.
     *
     * @param symbols the symbols
     * @param length the number of symbols
     */
    void tally(final byte[] symbols, final int length) {
        Arrays.fill(counts, 0);
        distinct = 0;
        for (var i = 0; i < length; i++) {
            final var symbol = symbols[i] & 0xFF;
            if (counts[symbol] == 0) {
                distinct++;
            }
            counts[symbol]++;
        }
        total = length;
    }

    /**
     * The encoding mode: 1 (RLE) for a single symbol, otherwise whichever of 0 (predefined) and 2 (custom, with the
     * table built and its description written) costs fewer estimated bits, the description included.
     *
     * @param predefined the predefined distribution
     * @param standard the predefined accuracy log
     * @param most the largest accuracy log a custom table may use
     * @param header where a custom table's description goes
     * @return the mode
     */
    int mode(final int[] predefined, final int standard, final int most, final Bits header) {
        if (distinct == 1) {
            return 1;
        }
        final var fixed = cost(predefined, standard);
        if (total < 16 && Double.isFinite(fixed)) {
            return 0;
        }
        build(counts, most, highest);
        header.clear();
        describe(header);
        final var custom = cost(normalized, log) + header.length() * 8.0;
        return custom < fixed ? 2 : 0;
    }

    /** The estimated bits to code the counted symbols with {@code table}; a symbol absent from it is infinite. */
    private double cost(final int[] table, final int accuracy) {
        var bits = 0.0;
        for (var symbol = 0; symbol < counts.length; symbol++) {
            if (counts[symbol] == 0) {
                continue;
            }
            final var weight = symbol < table.length ? table[symbol] : 0;
            if (weight == 0) {
                return Double.POSITIVE_INFINITY;
            }
            bits += counts[symbol] * (accuracy - Math.log(weight < 0 ? 1 : weight) / LN2);
        }
        return bits;
    }

    /**
     * Normalizes {@code frequencies[0, top]}: the table log follows the number of samples, as zstd's
     * {@code FSE_optimalTableLog} does, capped at {@code most}; counts are rounded to the nearest value (at least 1)
     * and the remainder goes to the most frequent symbol.
     *
     * @param frequencies the counts, at least {@code top + 1} of them
     * @param most the largest accuracy log
     * @param top the largest symbol
     */
    void build(final int[] frequencies, final int most, final int top) {
        var sum = 0L;
        var kinds = 0;
        var largest = 0;
        for (var i = 0; i <= top; i++) {
            if (frequencies[i] > 0) {
                sum += frequencies[i];
                kinds++;
                if (frequencies[i] > frequencies[largest]) {
                    largest = i;
                }
            }
        }
        if (sum == 0) {
            throw new IllegalStateException("no symbols to encode");
        }
        var chosen = Math.min(most, Math.max(5, 64 - Long.numberOfLeadingZeros(Math.max(1, sum - 1)) - 2));
        while ((1 << chosen) < kinds && chosen < most) {
            chosen++;
        }
        log = chosen;
        final var size = 1 << log;
        var assigned = 0;
        for (var i = 0; i <= top; i++) {
            final var frequency = frequencies[i];
            normalized[i] = 0;
            if (frequency > 0) {
                final var count = (int) Math.max(1, (frequency * (long) size + sum / 2) / sum);
                assigned += count;
                normalized[i] = count;
            }
        }
        var difference = size - assigned;
        if (normalized[largest] + difference >= 1) {
            normalized[largest] += difference;
            return;
        }
        while (difference < 0) {
            var biggest = -1;
            for (var i = 0; i <= top; i++) {
                if (normalized[i] > 1 && (biggest < 0 || normalized[i] > normalized[biggest])) {
                    biggest = i;
                }
            }
            final var reduce = Math.min(-difference, normalized[biggest] - 1);
            normalized[biggest] -= reduce;
            difference += reduce;
        }
    }

    /**
     * Writes the description of the normalized counts (RFC 8878 section 4.1.1), padded to a byte.
     *
     * @param bits the destination
     */
    void describe(final Bits bits) {
        bits.write(log - 5, 4);
        final var size = 1 << log;
        var remaining = size + 1;
        var threshold = size;
        var width = log + 1;
        var symbol = 0;
        var zero = false;
        while (symbol <= highest && remaining > 1) {
            if (zero) {
                var zeros = 0;
                while (symbol + zeros <= highest && normalized[symbol + zeros] == 0) {
                    zeros++;
                }
                var left = zeros;
                while (left >= 3) {
                    bits.write(3, 2);
                    left -= 3;
                }
                bits.write(left, 2);
                symbol += zeros;
                zero = false;
                continue;
            }
            final var count = normalized[symbol];
            final var value = count + 1;
            final var max = (2 * threshold - 1) - remaining;
            if (value < max) {
                bits.write(value, width - 1);
            } else if (value < threshold) {
                bits.write(value, width);
            } else {
                bits.write(value + max, width);
            }
            remaining -= count < 0 ? 1 : count;
            zero = count == 0;
            while (remaining < threshold && remaining > 1) {
                width--;
                threshold >>= 1;
            }
            symbol++;
        }
        bits.align();
    }

    /**
     * The first symbol with a non-zero count: the RLE mode's symbol.
     *
     * @return the symbol
     */
    int single() {
        for (var i = 0; i < counts.length; i++) {
            if (counts[i] > 0) {
                return i;
            }
        }
        return 0;
    }
}
