package com.libdbm.compress.brotli.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Lengths;

/**
 * Encodes the meta-blocks of one stream, keeping the match finder's history and the last distance between them, and
 * writes the stream header and end.
 *
 * <p>Callers pass stream positions. The match finder holds them relative to an origin that moves forward by half of
 * {@link #REBASE} once a meta-block starts {@link #REBASE} or more bytes past it. The move depends only on where
 * meta-blocks start, so the block and streaming encoders move it at the same points and give the same output; it is a
 * multiple of every chain size, so chain slots are unchanged by it.
 */
final class Emitter {

    /** The bytes per meta-block. */
    static final int BLOCK = 1 << 18;

    /** The distance past the origin at which the finder's positions are rebased; see the class documentation. */
    private static final int REBASE = 1 << 30;

    /** The explicit-distance cell for each (insert range, copy range), as {@code CELLS[insert / 8 * 3 + copy / 8]}. */
    private static final int[] CELLS = {2, 3, 6, 4, 5, 8, 7, 9, 10};

    private final Finder finder;
    private final Finder.Commands commands = new Finder.Commands();

    /** Per command: its symbol, distance code (-1 for none) and the code's extra bits, reused across meta-blocks. */
    private int[] symbols = new int[256];
    private int[] codes = new int[256];
    private int[] extras = new int[256];

    /** Builds the code lengths of every meta-block's codes, reusing its working arrays. */
    private final Lengths builder = new Lengths();

    /** Symbol counts per meta-block, cleared before each. */
    private final int[] literalCounts = new int[256];
    private final int[] commandCounts = new int[704];
    private final int[] distanceCounts = new int[64];

    /** The stream position that the finder's position 0 stands for. */
    private long origin;

    /**
     * The decoder's last distance, distance code 0 (section 4). Only code 0 and explicit codes are written, so the
     * rest of the ring is unused.
     */
    private int last = 4;

    /**
     * An encoder for one stream.
     *
     * @param level the level, 1-11
     * @param window {@code WBITS}, 10-24
     * @param size the stream's length, or -1 when it is not known
     */
    Emitter(final int level, final int window, final long size) {
        this.finder = new Finder(level, window, size);
    }

    /**
     * The chain size, as bits, this encoder's finder was made with.
     *
     * @return the chain bits
     */
    int bits() {
        return finder.bits();
    }

    /**
     * Starts a new stream at stream position {@code position}, which must be past every position written so far,
     * keeping the finder's tables: the output is the same as from a new encoder.
     *
     * @param position the new stream's first position
     */
    void restart(final long position) {
        while (position - origin >= REBASE) {
            finder.shift(REBASE >> 1);
            origin += REBASE >> 1;
        }
        finder.restart((int) (position - origin));
        last = 4;
    }

    /**
     * Writes the stream header for a window of {@code (1 << bits) - 16} bytes (section 9.1).
     *
     * @param writer the output
     * @param bits {@code WBITS}, 10-24
     */
    static void header(final BitWriter writer, final int bits) {
        if (bits == 16) {
            writer.bits(0, 1);
        } else if (bits == 17) {
            writer.bits(1, 7);
        } else if (bits > 17) {
            writer.bits(1 | (bits - 17) << 1, 4);
        } else {
            writer.bits(1 | (bits - 8) << 4, 7);
        }
    }

    /**
     * Ends the stream with an empty last meta-block ({@code ISLAST}, {@code ISLASTEMPTY}).
     *
     * @param writer the output
     */
    static void end(final BitWriter writer) {
        writer.bits(3, 2);
        writer.align();
    }

    /** Writes the header of a data meta-block of {@code length} bytes, never the last (section 9.2). */
    private static void meta(final BitWriter writer, final int length, final boolean stored) {
        writer.bits(0, 1);
        final var value = length - 1;
        final var nibbles = value < 1 << 16 ? 4 : value < 1 << 20 ? 5 : 6;
        writer.bits(nibbles - 4, 2);
        for (var i = 0; i < nibbles; i++) {
            writer.bits((value >> (4 * i)) & 0xF, 4);
        }
        writer.bits(stored ? 1 : 0, 1);
    }

    /**
     * Writes stream positions {@code [start, end)} as one meta-block: compressed, or stored when that is smaller.
     *
     * @param writer the output
     * @param data the bytes, the first at stream position {@code base}
     * @param limit the end of the valid bytes in {@code data}
     * @param base the stream position of {@code data[0]}
     * @param start the first position written
     * @param end the position after the last
     */
    void write(final BitWriter writer, final byte[] data, final int limit, final long base, final long start,
            final long end) {
        while (start - origin >= REBASE) {
            finder.shift(REBASE >> 1);
            origin += REBASE >> 1;
        }
        commands.clear();
        finder.find(data, limit, (int) (base - origin), (int) (start - origin), (int) (end - origin), commands);
        final var mark = writer.position();
        final var saved = last;
        final var length = (int) (end - start);
        final var offset = (int) (start - base);
        compressed(writer, data, offset, length);
        if (writer.position() - mark >= length * 8L + 32) {
            writer.rewind(mark);
            last = saved;
            meta(writer, length, true);
            writer.align();
            writer.bytes(data, offset, length);
        }
    }

    /** The insert and copy length codes of the lengths below {@link #SMALL}, by lookup. */
    private static final int SMALL = 256;
    private static final byte[] INSERTS = codes(Tables.INSERT_BASE);
    private static final byte[] COPIES = codes(Tables.COPY_BASE);

    private static byte[] codes(final int[] base) {
        final var table = new byte[SMALL];
        // Lengths below the first base (copies of 0 and 1) have no code and are never looked up.
        for (var value = base[0]; value < SMALL; value++) {
            table[value] = (byte) scan(base, value);
        }
        return table;
    }

    /**
     * The code of {@code value} in a length table: the last code whose base is at most {@code value}.
     *
     * @param base the code bases, ascending
     * @param value the length
     * @return the code
     */
    static int scan(final int[] base, final int value) {
        var code = base.length - 1;
        while (base[code] > value) {
            code--;
        }
        return code;
    }

    /**
     * The insert length code of {@code insert}.
     *
     * @param insert the insert length
     * @return the code
     */
    static int insert(final int insert) {
        return insert < SMALL ? INSERTS[insert] : scan(Tables.INSERT_BASE, insert);
    }

    /**
     * The copy length code of {@code copy}, at least 2.
     *
     * @param copy the copy length
     * @return the code
     */
    static int copy(final int copy) {
        return copy < SMALL ? COPIES[copy] : scan(Tables.COPY_BASE, copy);
    }

    private void compressed(final BitWriter writer, final byte[] data, final int offset, final int length) {
        final var count = commands.count;
        if (symbols.length < count) {
            symbols = new int[commands.inserts.length];
            codes = new int[commands.inserts.length];
            extras = new int[commands.inserts.length];
        }
        Arrays.fill(literalCounts, 0);
        Arrays.fill(commandCounts, 0);
        Arrays.fill(distanceCounts, 0);

        var position = offset;
        for (var i = 0; i < count; i++) {
            final var insert = commands.inserts[i];
            final var copy = commands.copies[i];
            final var distance = commands.distances[i];
            for (var p = position; p < position + insert; p++) {
                literalCounts[data[p] & 0xFF]++;
            }
            position += insert + copy;
            final var insertCode = insert(insert);
            final var copyCode = copy == 0 ? 0 : copy(copy);
            final var repeat = copy == 0 || distance == last;
            final int cell;
            if (repeat && insertCode < 8 && copyCode < 16) {
                cell = copyCode >> 3;
                codes[i] = -1;
            } else {
                cell = CELLS[(insertCode >> 3) * 3 + (copyCode >> 3)];
                if (copy == 0) {
                    codes[i] = -1;
                } else if (distance == last) {
                    codes[i] = 0;
                } else {
                    final var value = distance + 3;
                    final var bits = 30 - Integer.numberOfLeadingZeros(value);
                    final var odd = (value >> bits) & 1;
                    codes[i] = 16 + 2 * (bits - 1) + odd;
                    extras[i] = value - ((2 + odd) << bits);
                    last = distance;
                }
            }
            if (codes[i] >= 0) {
                distanceCounts[codes[i]]++;
            }
            final var symbol = (cell << 6) | ((insertCode & 7) << 3) | (copyCode & 7);
            symbols[i] = symbol;
            commandCounts[symbol]++;
        }

        final var literals = Codes.build(literalCounts, builder);
        final var commandCodes = Codes.build(commandCounts, builder);
        final var distances = Codes.build(distanceCounts, builder);

        meta(writer, length, false);
        // NBLTYPESL, NBLTYPESI, NBLTYPESD = 1; NPOSTFIX = 0; NDIRECT = 0; context mode LSB6; NTREESL, NTREESD = 1.
        writer.bits(0, 3);
        writer.bits(0, 2);
        writer.bits(0, 4);
        writer.bits(0, 2);
        writer.bits(0, 2);
        literals.describe(writer);
        commandCodes.describe(writer);
        distances.describe(writer);

        position = offset;
        for (var i = 0; i < count; i++) {
            final var insert = commands.inserts[i];
            final var copy = commands.copies[i];
            final var symbol = symbols[i];
            commandCodes.put(writer, symbol);
            final var cell = symbol >> 6;
            final var insertCode = Tables.INSERT_CELLS[cell] + ((symbol >> 3) & 7);
            final var copyCode = Tables.COPY_CELLS[cell] + (symbol & 7);
            writer.bits(insert - Tables.INSERT_BASE[insertCode], Tables.INSERT_BITS[insertCode]);
            final var written = copy == 0 ? Tables.COPY_BASE[copyCode] : copy;
            writer.bits(written - Tables.COPY_BASE[copyCode], Tables.COPY_BITS[copyCode]);
            for (var p = position; p < position + insert; p++) {
                literals.put(writer, data[p] & 0xFF);
            }
            position += insert + copy;
            final var code = codes[i];
            if (code >= 0) {
                distances.put(writer, code);
                if (code >= 16) {
                    writer.bits(extras[i], 1 + ((code - 16) >> 1));
                }
            }
        }
    }
}
