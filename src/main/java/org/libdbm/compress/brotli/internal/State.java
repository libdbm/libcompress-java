package org.libdbm.compress.brotli.internal;

import java.util.Arrays;
import org.libdbm.compress.internal.Malformed;

/**
 * The decoder state a Brotli stream carries from meta-block to meta-block (the window and the last four distances),
 * and the decoding of one compressed meta-block (RFC 7932 sections 9.2 and 9.3).
 */
final class State {

    /** Block count codes (section 6): extra bits and base value. */
    private static final int[] COUNT_BITS = {2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12,
        13, 24};
    private static final int[] COUNT_BASE = {1, 5, 9, 13, 17, 25, 33, 41, 49, 65, 81, 97, 113, 145, 177, 209, 241, 305,
        369, 497, 753, 1265, 2289, 4337, 8433, 16625};

    /** Short distance codes 0-15 (section 4): which of the last distances (0 the latest) and the delta added. */
    private static final int[] SLOTS = {0, 1, 2, 3, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1};
    private static final int[] DELTAS = {0, 0, 0, 0, -1, 1, -2, 2, -3, 3, -1, 1, -2, 2, -3, 3};

    /** The literal context of the four modes (section 7.1): {@code CONTEXTS[mode * 512 + p1] | [... + 256 + p2]}. */
    private static final byte[] CONTEXTS = contexts();

    /** A count larger than any meta-block, for a category with one block type. */
    private static final int UNBOUNDED = 1 << 28;

    /** The largest backward distance (section 9.1). */
    private final int window;

    /** The last four distances, the latest at {@code ring[(index - 1) & 3]}. */
    private final int[] ring = {16, 15, 11, 4};
    private int index;

    /**
     * The state of a stream with {@code WBITS} {@code bits}.
     *
     * @param bits the window bits, 10-24
     */
    State(final int bits) {
        this.window = (1 << bits) - 16;
    }

    /**
     * The window: the largest backward distance.
     *
     * @return the window in bytes
     */
    int window() {
        return window;
    }

    /**
     * The last four distances and where the next goes, so a meta-block that runs out of input can be undone.
     *
     * @return the saved distances
     */
    int[] save() {
        return new int[] {ring[0], ring[1], ring[2], ring[3], index};
    }

    /**
     * Puts back the distances {@link #save()} returned.
     *
     * @param saved the saved distances
     */
    void restore(final int[] saved) {
        System.arraycopy(saved, 0, ring, 0, 4);
        index = saved[4];
    }

    /** The block switching state of one category: literals, commands or distances (section 6). */
    private static final class Category {

        private final int types;
        private final Prefix kinds;
        private final Prefix counts;
        private int count;
        private int type;
        private int previous = 1;

        private Category(final BitReader reader) {
            this.types = count(reader);
            if (types < 2) {
                this.kinds = null;
                this.counts = null;
                this.count = UNBOUNDED;
            } else {
                this.kinds = Prefix.read(reader, types + 2);
                this.counts = Prefix.read(reader, 26);
                this.count = length(reader, counts);
            }
        }

        /** Takes one element of the current block, reading a block switch command first when the block is spent. */
        int take(final BitReader reader) {
            if (count == 0) {
                final var symbol = kinds.read(reader);
                var value = switch (symbol) {
                    case 0 -> previous;
                    case 1 -> type + 1;
                    default -> symbol - 2;
                };
                if (value >= types) {
                    value -= types;
                }
                previous = type;
                type = value;
                count = length(reader, counts);
            }
            count--;
            return type;
        }
    }

    private static int length(final BitReader reader, final Prefix code) {
        final var symbol = code.read(reader);
        return COUNT_BASE[symbol] + reader.bits(COUNT_BITS[symbol]);
    }

    /** Reads a value 1-256 in the variable-length code of NBLTYPES and NTREES (section 9.2). */
    private static int count(final BitReader reader) {
        if (reader.bit() == 0) {
            return 1;
        }
        final var bits = reader.bits(3);
        return (1 << bits) + reader.bits(bits) + 1;
    }

    /** Reads a context map of {@code size} entries over {@code trees} trees (section 7.3). */
    static byte[] map(final BitReader reader, final int size, final int trees) {
        final var map = new byte[size];
        final var run = reader.bit() == 1 ? reader.bits(4) + 1 : 0;
        final var code = Prefix.read(reader, trees + run);
        var i = 0;
        while (i < size) {
            final var symbol = code.read(reader);
            if (symbol == 0) {
                i++;
            } else if (symbol <= run) {
                final var zeros = (1 << symbol) + reader.bits(symbol);
                if (zeros > size - i) {
                    throw Malformed.format("context map run is too long");
                }
                i += zeros;
            } else {
                map[i++] = (byte) (symbol - run);
            }
        }
        if (reader.bit() == 1) {
            // The inverse move-to-front transform.
            final var order = new byte[256];
            for (var j = 0; j < 256; j++) {
                order[j] = (byte) j;
            }
            for (var j = 0; j < size; j++) {
                final var position = map[j] & 0xFF;
                final var value = order[position];
                map[j] = value;
                System.arraycopy(order, 0, order, 1, position);
                order[0] = value;
            }
        }
        return map;
    }

    /**
     * Decodes the body of the meta-block {@code header} into {@code output} from {@code at}, which must have room for
     * its {@link Header#size()} bytes: metadata is skipped, stored bytes copied, and compressed ones decoded.
     *
     * @param reader the input, after the header
     * @param header the meta-block header
     * @param output the history and the destination
     * @param at the first byte written
     * @param produced the stream position of {@code at}
     * @return the position after the meta-block
     */
    int body(final BitReader reader, final Header header, final byte[] output, final int at, final long produced) {
        return switch (header.type()) {
            case END -> at;
            case METADATA -> {
                reader.discard(header.length());
                yield at;
            }
            case STORED -> {
                reader.copy(output, at, header.length());
                yield at + header.length();
            }
            case COMPRESSED -> compressed(reader, output, at, produced, header.length());
        };
    }

    /**
     * Decodes one compressed meta-block of {@code length} bytes into {@code output} from {@code at}, which must have
     * room for them, after reading the rest of its header (section 9.2). The bytes before {@code at} are the stream's
     * history: at least as many as the window, or all of the stream when it is shorter.
     *
     * @param reader the input, after the meta-block header
     * @param output the history and the destination
     * @param at the first byte written
     * @param produced the stream position of {@code at}: the bytes the stream has decoded before this meta-block
     * @param length {@code MLEN}
     * @return the position after the meta-block
     */
    int compressed(final BitReader reader, final byte[] output, final int at, final long produced, final int length) {
        final var literals = new Category(reader);
        final var commands = new Category(reader);
        final var distances = new Category(reader);
        final var postfix = reader.bits(2);
        final var direct = reader.bits(4) << postfix;
        final var modes = new int[literals.types];
        for (var i = 0; i < modes.length; i++) {
            modes[i] = reader.bits(2) << 9;
        }
        final var literalTrees = count(reader);
        final var literalMap = literalTrees >= 2 ? map(reader, literals.types << 6, literalTrees)
                : new byte[literals.types << 6];
        final var distanceTrees = count(reader);
        final var distanceMap = distanceTrees >= 2 ? map(reader, distances.types << 2, distanceTrees)
                : new byte[distances.types << 2];
        final var literalCodes = new Prefix[literalTrees];
        for (var i = 0; i < literalTrees; i++) {
            literalCodes[i] = Prefix.read(reader, 256);
        }
        final var commandCodes = new Prefix[commands.types];
        for (var i = 0; i < commands.types; i++) {
            commandCodes[i] = Prefix.read(reader, 704);
        }
        final var alphabet = 16 + direct + (48 << postfix);
        final var distanceCodes = new Prefix[distanceTrees];
        for (var i = 0; i < distanceTrees; i++) {
            distanceCodes[i] = Prefix.read(reader, alphabet);
        }

        final var mask = (1 << postfix) - 1;
        final var origin = produced - at;
        var position = at;
        var remaining = length;
        while (remaining > 0) {
            final var command = commandCodes[commands.take(reader)].read(reader);
            final var cell = command >> 6;
            final var insertCode = Tables.INSERT_CELLS[cell] + ((command >> 3) & 7);
            final var copyCode = Tables.COPY_CELLS[cell] + (command & 7);
            final var insert = Tables.INSERT_BASE[insertCode] + reader.bits(Tables.INSERT_BITS[insertCode]);
            final var copy = Tables.COPY_BASE[copyCode] + reader.bits(Tables.COPY_BITS[copyCode]);
            if (insert > remaining) {
                throw Malformed.format("insert length exceeds MLEN");
            }
            if (insert > 0) {
                var p1 = origin + position > 0 ? output[position - 1] & 0xFF : 0;
                var p2 = origin + position > 1 ? output[position - 2] & 0xFF : 0;
                final var end = position + insert;
                while (position < end) {
                    final var type = literals.take(reader);
                    final var table = modes[type];
                    final var context = CONTEXTS[table + p1] | CONTEXTS[table + 256 + p2];
                    final var value = literalCodes[literalMap[(type << 6) + context] & 0xFF].read(reader);
                    output[position++] = (byte) value;
                    p2 = p1;
                    p1 = value;
                }
                remaining -= insert;
                if (remaining == 0) {
                    break;
                }
            }
            var code = 0;
            final int distance;
            if (cell < 2) {
                distance = ring[(index - 1) & 3];
            } else {
                final var type = distances.take(reader);
                final var context = copy > 4 ? 3 : copy - 2;
                code = distanceCodes[distanceMap[(type << 2) + context] & 0xFF].read(reader);
                if (code < 16) {
                    distance = ring[(index - 1 - SLOTS[code]) & 3] + DELTAS[code];
                    if (distance <= 0) {
                        throw Malformed.format("invalid short distance code");
                    }
                } else if (code < 16 + direct) {
                    distance = code - 15;
                } else {
                    final var value = code - direct - 16;
                    final var bits = 1 + (value >> (postfix + 1));
                    final var offset = ((2 + ((value >> postfix) & 1)) << bits) - 4;
                    distance = ((offset + reader.bits(bits)) << postfix) + (value & mask) + direct + 1;
                }
            }
            final var reach = Math.min(origin + position, window);
            if (distance > reach) {
                final var written = Dictionary.word(output, position, copy, (int) (distance - reach - 1),
                        remaining);
                position += written;
                remaining -= written;
                continue;
            }
            if (code != 0) {
                ring[index & 3] = distance;
                index++;
            }
            if (copy > remaining) {
                throw Malformed.format("copy length exceeds MLEN");
            }
            copy(output, position - distance, position, copy);
            position += copy;
            remaining -= copy;
        }
        return position;
    }

    /**
     * Copies {@code length} bytes from {@code from} to {@code to}, a later position; the two may overlap, when the
     * copy repeats the bytes between them. An overlapping copy doubles: each step copies everything written so far,
     * which repeats with the same period, so a run of {@code n} bytes takes about {@code log n} array copies.
     *
     * @param output the history and the destination
     * @param from the first byte copied
     * @param to the first byte written
     * @param length the number of bytes
     */
    static void copy(final byte[] output, final int from, final int to, final int length) {
        final var distance = to - from;
        if (distance >= length) {
            System.arraycopy(output, from, output, to, length);
        } else if (distance == 1) {
            Arrays.fill(output, to, to + length, output[from]);
        } else if (length < 32) {
            for (var i = 0; i < length; i++) {
                output[to + i] = output[from + i];
            }
        } else {
            // output[from, to + done) repeats with period distance, so it can be copied whole without overlap.
            var done = 0;
            while (done < length) {
                final var size = Math.min(length - done, distance + done);
                System.arraycopy(output, from, output, to + done, size);
                done += size;
            }
        }
    }

    private static byte[] contexts() {
        final var table = new byte[2048];
        for (var value = 0; value < 256; value++) {
            table[value] = (byte) (value & 0x3F);
            table[512 + value] = (byte) (value >> 2);
            table[1024 + value] = Tables.LUT0[value];
            table[1024 + 256 + value] = Tables.LUT1[value];
            table[1536 + value] = (byte) (Tables.LUT2[value] << 3);
            table[1536 + 256 + value] = Tables.LUT2[value];
        }
        return table;
    }
}
