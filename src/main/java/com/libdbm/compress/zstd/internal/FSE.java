package com.libdbm.compress.zstd.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * An FSE decoding table (RFC 8878 section 4.1.1), built from normalized counts: each state holds a symbol, the bits to
 * read for the next state, and the next state's baseline.
 */
final class FSE {

    /** The decoded symbol of each state. */
    final int[] symbols;

    /** The bits to read after each state. */
    final int[] bits;

    /** The baseline the read bits are added to for the next state. */
    final int[] baselines;

    /** The accuracy log: the table has {@code 1 << log} states. */
    int log;

    private final int[] spread;
    private final int[] next;

    /**
     * A table of at most {@code 1 << most} states for symbols below {@code symbols}.
     *
     * @param most the largest accuracy log
     * @param alphabet the number of symbols
     */
    FSE(final int most, final int alphabet) {
        final var size = 1 << most;
        this.symbols = new int[size];
        this.bits = new int[size];
        this.baselines = new int[size];
        this.spread = new int[size];
        this.next = new int[alphabet];
    }

    /**
     * Builds the table for {@code counts[0, alphabet)} at accuracy {@code log}.
     *
     * @param counts the normalized counts; -1 marks a probability below one
     * @param alphabet the number of counts
     * @param log the accuracy log
     */
    void build(final int[] counts, final int alphabet, final int log) {
        this.log = log;
        final var size = 1 << log;
        final var mask = size - 1;
        final var step = (size >> 1) + (size >> 3) + 3;
        Arrays.fill(spread, 0, size, -1);
        var high = size - 1;
        for (var symbol = 0; symbol < alphabet; symbol++) {
            if (counts[symbol] == -1) {
                spread[high--] = symbol;
                next[symbol] = 1;
            }
        }
        var position = 0;
        for (var symbol = 0; symbol < alphabet; symbol++) {
            final var frequency = counts[symbol];
            if (frequency <= 0) {
                continue;
            }
            next[symbol] = frequency;
            for (var i = 0; i < frequency; i++) {
                var attempts = 0;
                while (spread[position] != -1) {
                    position = (position + step) & mask;
                    if (++attempts > size * 2) {
                        throw Malformed.format("FSE: unable to find a free position in the table");
                    }
                }
                spread[position] = symbol;
                position = (position + step) & mask;
            }
        }
        for (var state = 0; state < size; state++) {
            final var symbol = spread[state];
            if (symbol < 0) {
                throw Malformed.format("FSE: incomplete decoding table (no symbol at state " + state + ")");
            }
            final var value = next[symbol];
            next[symbol] = value + 1;
            final var width = log - (31 - Integer.numberOfLeadingZeros(value));
            symbols[state] = symbol;
            bits[state] = width;
            baselines[state] = (value << width) - size;
        }
    }

    /**
     * Builds the single-symbol table an RLE mode uses: one state, zero bits.
     *
     * @param symbol the repeated symbol
     */
    void single(final int symbol) {
        log = 0;
        symbols[0] = symbol;
        bits[0] = 0;
        baselines[0] = 0;
    }

    /**
     * Reads normalized counts (RFC 8878 section 4.1.1) from {@code data[offset, end)} into {@code counts}.
     *
     * @param data the input
     * @param offset the first byte of the description
     * @param end the end of the block
     * @param counts where the counts go, at least {@code highest + 1} long, cleared first
     * @param highest the largest symbol value
     * @param most the largest accuracy log
     * @return the accuracy log in the low 8 bits and the offset after the description above them
     * @throws Malformed for an invalid description
     */
    static long counts(final byte[] data, final int offset, final int end, final int[] counts, final int highest,
            final int most) {
        Arrays.fill(counts, 0, highest + 1, 0);
        final var reader = new Forward(data, offset, end);
        final var log = reader.read(4) + 5;
        if (log > most) {
            throw Malformed.format("FSE accuracy log " + log + " exceeds maximum " + most);
        }
        var remaining = (1 << log) + 1;
        var threshold = 1 << log;
        var width = log + 1;
        var symbol = 0;
        var zero = false;
        while (symbol <= highest && remaining > 1) {
            if (zero) {
                while (true) {
                    final var code = reader.read(2);
                    symbol += code;
                    if (symbol > highest + 1) {
                        throw Malformed.format("zero run exceeds symbol capacity");
                    }
                    if (code < 3) {
                        break;
                    }
                }
                zero = false;
                continue;
            }
            final var max = (2 * threshold - 1) - remaining;
            final var low = width - 1;
            final var value = low > 0 ? reader.peek(low) : 0;
            int count;
            if (value < max) {
                if (low > 0) {
                    reader.skip(low);
                }
                count = value;
            } else {
                count = reader.read(width);
                if (count >= threshold) {
                    count -= max;
                }
            }
            count -= 1;
            remaining = count >= 0 ? remaining - count : remaining + count;
            counts[symbol] = count;
            symbol++;
            zero = count == 0;
            if (remaining < threshold) {
                if (remaining <= 1) {
                    break;
                }
                width = 32 - Integer.numberOfLeadingZeros(remaining);
                threshold = 1 << (width - 1);
            }
        }
        if (remaining != 1) {
            throw Malformed.format("invalid normalized counts (remaining=" + remaining + ")");
        }
        return (long) (offset + reader.bytes()) << 8 | log;
    }

    /** The forward bit reader of an FSE table description. */
    private static final class Forward {

        private final byte[] data;
        private final int start;
        private final int end;
        private int position;
        private long buffer;
        private int available;

        Forward(final byte[] data, final int start, final int end) {
            this.data = data;
            this.start = start;
            this.end = end;
            this.position = start;
        }

        private void ensure(final int count) {
            while (available < count) {
                if (position >= end) {
                    throw Malformed.format("unexpected end of data in an FSE table description");
                }
                buffer |= (long) (data[position++] & 0xFF) << available;
                available += 8;
            }
        }

        int read(final int count) {
            if (count == 0) {
                return 0;
            }
            ensure(count);
            final var value = (int) (buffer & ((1L << count) - 1));
            buffer >>>= count;
            available -= count;
            return value;
        }

        int peek(final int count) {
            ensure(count);
            return (int) (buffer & ((1L << count) - 1));
        }

        void skip(final int count) {
            ensure(count);
            buffer >>>= count;
            available -= count;
        }

        int bytes() {
            return ((position - start) * 8 - available + 7) >> 3;
        }
    }
}
