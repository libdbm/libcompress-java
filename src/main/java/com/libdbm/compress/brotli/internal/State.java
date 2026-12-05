package com.libdbm.compress.brotli.internal;

import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;
import com.libdbm.compress.internal.Matches;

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

    /**
     * Packed insert-and-copy command table (704 entries): bits 0-15 hold {@code insertBase}, bits 16-20
     * {@code insertBits}, bits 21-32 {@code copyBase}, bits 33-37 {@code copyBits}, and bit 63 is set when the
     * command reuses the last distance ({@code cell < 2}).
     */
    private static final long[] COMMANDS = commands();

    /** A count larger than any meta-block, for a category with one block type. */
    private static final int UNBOUNDED = 1 << 28;

    /** The largest backward distance (section 9.1). */
    private int window;

    /** The last four distances, the latest at {@code ring[(index - 1) & 3]}. */
    private final int[] ring = {16, 15, 11, 4};
    private int index;

    /** Reusable work buffers for building prefix tables across meta-blocks and pages. */
    private final Prefix.Scratch scratch = new Prefix.Scratch();

    /**
     * The state of a stream with {@code WBITS} {@code bits}.
     *
     * @param bits the window bits, 10-24
     */
    State(final int bits) {
        this.window = (1 << bits) - 16;
    }

    /** Resets the window and distance ring for a new stream, reusing the scratch buffers. */
    void reset(final int bits) {
        this.window = (1 << bits) - 16;
        ring[0] = 16;
        ring[1] = 15;
        ring[2] = 11;
        ring[3] = 4;
        index = 0;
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
        int count;
        int type;
        private int previous = 1;

        private Category(final BitReader reader, final Prefix.Scratch scratch) {
            this.types = count(reader);
            if (types < 2) {
                this.kinds = null;
                this.counts = null;
                this.count = UNBOUNDED;
            } else {
                this.kinds = Prefix.read(reader, types + 2, 8, scratch);
                this.counts = Prefix.read(reader, 26, 8, scratch);
                this.count = length(reader, counts);
            }
        }

        /** Switches to the next block type when {@link #count} reaches zero. */
        void advance(final BitReader reader) {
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

        /** Takes one element of the current block, reading a block switch command first when the block is spent. */
        int take(final BitReader reader) {
            if (count == 0) {
                advance(reader);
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
        return map(reader, size, trees, new Prefix.Scratch());
    }

    private static byte[] map(final BitReader reader, final int size, final int trees, final Prefix.Scratch scratch) {
        final var map = new byte[size];
        final var run = reader.bit() == 1 ? reader.bits(4) + 1 : 0;
        final var code = Prefix.read(reader, trees + run, 8, scratch);
        var i = 0;
        while (i < size) {
            final var symbol = code.read(reader);
            if (symbol == 0) {
                i++;
            } else if (symbol <= run) {
                final var zeros = (1 << symbol) + reader.bits(symbol);
                if (zeros > size - i) {
                    throw Malformed.format("Context map run is too long");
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
     * <p>The prefix-table lookups are written out in place: this method is large enough to use up C2's inlining
     * budget, and a shared lookup method was then compiled as a call at most of its sites.
     *
     * @param reader the input, after the meta-block header
     * @param output the history and the destination
     * @param at the first byte written
     * @param produced the stream position of {@code at}: the bytes the stream has decoded before this meta-block
     * @param length {@code MLEN}
     * @return the position after the meta-block
     */
    int compressed(final BitReader reader, final byte[] output, final int at, final long produced, final int length) {
        final var literals = new Category(reader, scratch);
        final var commands = new Category(reader, scratch);
        final var distances = new Category(reader, scratch);
        final var postfix = reader.bits(2);
        final var direct = reader.bits(4) << postfix;
        final var modes = new int[literals.types];
        for (var i = 0; i < modes.length; i++) {
            modes[i] = reader.bits(2) << 9;
        }
        final var literalTrees = count(reader);
        final var literalMap = literalTrees >= 2 ? map(reader, literals.types << 6, literalTrees, scratch) : null;
        final var distanceTrees = count(reader);
        final var distanceMap = distanceTrees >= 2 ? map(reader, distances.types << 2, distanceTrees, scratch) : null;
        final var literalRoot = literalTrees == 1 ? Prefix.SINGLE_LITERAL_ROOT : Prefix.LITERAL_ROOT;
        final var literalCodes = new Prefix[literalTrees];
        for (var i = 0; i < literalTrees; i++) {
            literalCodes[i] = Prefix.read(reader, 256, literalRoot, scratch);
        }
        final var commandCodes = new Prefix[commands.types];
        for (var i = 0; i < commands.types; i++) {
            commandCodes[i] = Prefix.read(reader, 704, Prefix.COMMAND_ROOT, scratch);
        }
        final var alphabet = 16 + direct + (48 << postfix);
        final var distanceCodes = new Prefix[distanceTrees];
        for (var i = 0; i < distanceTrees; i++) {
            distanceCodes[i] = Prefix.read(reader, alphabet, Prefix.DISTANCE_ROOT, scratch);
        }
        final Prefix[] literalTable;
        if (literalMap != null) {
            literalTable = new Prefix[literalMap.length];
            for (var i = 0; i < literalMap.length; i++) {
                literalTable[i] = literalCodes[literalMap[i] & 0xFF];
            }
        } else {
            literalTable = null;
        }
        final var distanceTable = new Prefix[distances.types << 2];
        if (distanceMap != null) {
            for (var i = 0; i < distanceMap.length; i++) {
                distanceTable[i] = distanceCodes[distanceMap[i] & 0xFF];
            }
        } else {
            Arrays.fill(distanceTable, distanceCodes[0]);
        }

        final var data = reader.data;
        final var safe = reader.end - 16;
        final var limit = at + length;
        final var mask = (1 << postfix) - 1;
        final var origin = produced - at;
        final var singleLiteral = literalCodes[0];
        var position = at;
        var remaining = length;
        var next = reader.next;
        var bits = reader.hold;
        var have = reader.count;

        while (remaining > 0) {
            final long command;
            final int insert;
            final int copy;
            if (next <= safe) {
                if (commands.count == 0) {
                    reader.sync(next, bits, have);
                    commands.advance(reader);
                    next = reader.next;
                    bits = reader.hold;
                    have = reader.count;
                }
                commands.count--;
                if (next <= safe) {
                    // Refill #1: >= 56 bits covers the command (<= 15) and the insert extra bits (<= 24), 39 bits; next
                    // advances by at most 7, leaving next <= end - 9, so a second refill for the copy extra bits is
                    // still in bounds.
                    bits |= (long) LONG.get(data, next) << have;
                    next += (63 - have) >>> 3;
                    have |= 56;
                    final var tree = commandCodes[commands.type];
                    final var table = tree.table;
                    var entry = table[(int) bits & tree.mask];
                    if (entry < 0) {
                        entry = table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> tree.root) & (entry & 0x7F))];
                    }
                    bits >>>= entry;
                    have -= entry & 0xF;
                    command = COMMANDS[entry >>> 16];
                    // The widths of the insert length's extra bits, then of the copy length's.
                    final var width = (int) (command >>> 16) & 0x1F;
                    insert = ((int) command & 0xFFFF) + ((int) bits & ((1 << width) - 1));
                    bits >>>= width;
                    have -= width;
                    final var span = (int) (command >>> 33) & 0x1F;
                    if (span != 0) {
                        if (have < 24) {
                            bits |= (long) LONG.get(data, next) << have;
                            next += (63 - have) >>> 3;
                            have |= 56;
                        }
                        copy = ((int) (command >>> 21) & 0xFFF) + ((int) bits & ((1 << span) - 1));
                        bits >>>= span;
                        have -= span;
                    } else {
                        copy = (int) (command >>> 21) & 0xFFF;
                    }
                } else {
                    reader.sync(next, bits, have);
                    command = COMMANDS[commandCodes[commands.type].read(reader)];
                    insert = ((int) command & 0xFFFF) + reader.bits((int) (command >>> 16) & 0x1F);
                    copy = ((int) (command >>> 21) & 0xFFF) + reader.bits((int) (command >>> 33) & 0x1F);
                    next = reader.next;
                    bits = reader.hold;
                    have = reader.count;
                }
            } else {
                reader.sync(next, bits, have);
                command = COMMANDS[commandCodes[commands.take(reader)].read(reader)];
                insert = ((int) command & 0xFFFF) + reader.bits((int) (command >>> 16) & 0x1F);
                copy = ((int) (command >>> 21) & 0xFFF) + reader.bits((int) (command >>> 33) & 0x1F);
                next = reader.next;
                bits = reader.hold;
                have = reader.count;
            }
            if (insert > remaining) {
                throw Malformed.format("Insert length exceeds MLEN");
            }
            if (insert > 0) {
                var left = insert;
                while (left > 0) {
                    if (literals.count == 0) {
                        reader.sync(next, bits, have);
                        literals.advance(reader);
                        next = reader.next;
                        bits = reader.hold;
                        have = reader.count;
                    }
                    final var chunk = Math.min(left, literals.count);
                    literals.count -= chunk;
                    left -= chunk;
                    final var stop = position + chunk;
                    if (literalTable == null) {
                        final var table = singleLiteral.table;
                        final var bitmask = singleLiteral.mask;
                        final var root = singleLiteral.root;
                        // Unroll 3 literals per refill: 3 * 15 = 45 <= 56 bits, always safe even on subtables.
                        while (position <= stop - 3 && next <= safe) {
                            bits |= (long) LONG.get(data, next) << have;
                            next += (63 - have) >>> 3;
                            have |= 56;
                            var entry = table[(int) bits & bitmask];
                            if (entry < 0) {
                                entry = table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            output[position] = (byte) (entry >>> 16);
                            entry = table[(int) bits & bitmask];
                            if (entry < 0) {
                                entry = table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            output[position + 1] = (byte) (entry >>> 16);
                            entry = table[(int) bits & bitmask];
                            if (entry < 0) {
                                entry = table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            output[position + 2] = (byte) (entry >>> 16);
                            position += 3;
                        }
                        while (position < stop && next <= safe) {
                            if (have < 15) {
                                bits |= (long) LONG.get(data, next) << have;
                                next += (63 - have) >>> 3;
                                have |= 56;
                            }
                            var entry = table[(int) bits & bitmask];
                            if (entry < 0) {
                                entry = table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            output[position++] = (byte) (entry >>> 16);
                        }
                        if (position < stop) {
                            reader.sync(next, bits, have);
                            while (position < stop) {
                                output[position++] = (byte) singleLiteral.read(reader);
                            }
                            next = reader.next;
                            bits = reader.hold;
                            have = reader.count;
                        }
                    } else {
                        final var mode = modes[literals.type];
                        final var upper = mode + 256;
                        final var base = literals.type << 6;
                        var last = origin + position > 0 ? output[position - 1] & 0xFF : 0;
                        var prior = origin + position > 1 ? output[position - 2] & 0xFF : 0;
                        while (position <= stop - 3 && next <= safe) {
                            bits |= (long) LONG.get(data, next) << have;
                            next += (63 - have) >>> 3;
                            have |= 56;
                            var tree = literalTable[base + (CONTEXTS[mode + last] | CONTEXTS[upper + prior])];
                            var entry = tree.table[(int) bits & tree.mask];
                            if (entry < 0) {
                                entry = tree.table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> tree.root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            prior = last;
                            last = entry >>> 16;
                            output[position] = (byte) last;
                            tree = literalTable[base + (CONTEXTS[mode + last] | CONTEXTS[upper + prior])];
                            entry = tree.table[(int) bits & tree.mask];
                            if (entry < 0) {
                                entry = tree.table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> tree.root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            prior = last;
                            last = entry >>> 16;
                            output[position + 1] = (byte) last;
                            tree = literalTable[base + (CONTEXTS[mode + last] | CONTEXTS[upper + prior])];
                            entry = tree.table[(int) bits & tree.mask];
                            if (entry < 0) {
                                entry = tree.table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> tree.root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            prior = last;
                            last = entry >>> 16;
                            output[position + 2] = (byte) last;
                            position += 3;
                        }
                        while (position < stop && next <= safe) {
                            if (have < 15) {
                                bits |= (long) LONG.get(data, next) << have;
                                next += (63 - have) >>> 3;
                                have |= 56;
                            }
                            final var tree = literalTable[base + (CONTEXTS[mode + last] | CONTEXTS[upper + prior])];
                            var entry = tree.table[(int) bits & tree.mask];
                            if (entry < 0) {
                                entry = tree.table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> tree.root) & (entry & 0x7F))];
                            }
                            bits >>>= entry;
                            have -= entry & 0xF;
                            prior = last;
                            last = entry >>> 16;
                            output[position++] = (byte) last;
                        }
                        if (position < stop) {
                            reader.sync(next, bits, have);
                            while (position < stop) {
                                final var context = CONTEXTS[mode + last] | CONTEXTS[upper + prior];
                                final var value = literalTable[base + context].read(reader);
                                output[position++] = (byte) value;
                                prior = last;
                                last = value;
                            }
                            next = reader.next;
                            bits = reader.hold;
                            have = reader.count;
                        }
                    }
                }
                remaining -= insert;
                if (remaining == 0) {
                    break;
                }
            }
            var code = 0;
            final int distance;
            if (command < 0) {
                distance = ring[(index - 1) & 3];
            } else {
                if (distances.count == 0) {
                    reader.sync(next, bits, have);
                    distances.advance(reader);
                    next = reader.next;
                    bits = reader.hold;
                    have = reader.count;
                }
                distances.count--;
                final var tree = distanceTable[(distances.type << 2) + (copy > 4 ? 3 : copy - 2)];
                if (next <= safe) {
                    // Refill: >= 56 bits covers distance code (<= 15) + extra bits (<= 24) = 39 bits.
                    bits |= (long) LONG.get(data, next) << have;
                    next += (63 - have) >>> 3;
                    have |= 56;
                    final var table = tree.table;
                    var entry = table[(int) bits & tree.mask];
                    if (entry < 0) {
                        entry = table[((entry >>> 16) & 0x7FFF) + ((int) (bits >>> tree.root) & (entry & 0x7F))];
                    }
                    bits >>>= entry;
                    have -= entry & 0xF;
                    code = entry >>> 16;
                    if (code < 16) {
                        distance = ring[(index - 1 - SLOTS[code]) & 3] + DELTAS[code];
                        if (distance <= 0) {
                            throw Malformed.format("Invalid short distance code");
                        }
                    } else if (code < 16 + direct) {
                        distance = code - 15;
                    } else {
                        final var value = code - direct - 16;
                        final var extraBits = 1 + (value >>> (postfix + 1));
                        final var offset = ((2 + ((value >>> postfix) & 1)) << extraBits) - 4;
                        final var extra = (int) bits & ((1 << extraBits) - 1);
                        bits >>>= extraBits;
                        have -= extraBits;
                        distance = ((offset + extra) << postfix) + (value & mask) + direct + 1;
                    }
                } else {
                    reader.sync(next, bits, have);
                    code = tree.read(reader);
                    distance = distance(reader, code, direct, postfix, mask);
                    next = reader.next;
                    bits = reader.hold;
                    have = reader.count;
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
                throw Malformed.format("Copy length exceeds MLEN");
            }
            if (copy <= 16 && distance >= 8 && position <= limit - 16) {
                final var from = position - distance;
                LONG.set(output, position, (long) LONG.get(output, from));
                LONG.set(output, position + 8, (long) LONG.get(output, from + 8));
            } else {
                Matches.copy(output, position, distance, copy, limit);
            }
            position += copy;
            remaining -= copy;
        }
        reader.sync(next, bits, have);
        return position;
    }

    private int distance(final BitReader reader, final int code, final int direct, final int postfix,
            final int mask) {
        if (code < 16) {
            final var distance = ring[(index - 1 - SLOTS[code]) & 3] + DELTAS[code];
            if (distance <= 0) {
                throw Malformed.format("Invalid short distance code");
            }
            return distance;
        }
        if (code < 16 + direct) {
            return code - 15;
        }
        final var value = code - direct - 16;
        final var extraBits = 1 + (value >>> (postfix + 1));
        final var offset = ((2 + ((value >>> postfix) & 1)) << extraBits) - 4;
        return ((offset + reader.bits(extraBits)) << postfix) + (value & mask) + direct + 1;
    }

    private static long[] commands() {
        final var table = new long[704];
        for (var command = 0; command < 704; command++) {
            final var cell = command >> 6;
            final var insertCode = Tables.INSERT_CELLS[cell] + ((command >> 3) & 7);
            final var copyCode = Tables.COPY_CELLS[cell] + (command & 7);
            table[command] = (long) Tables.INSERT_BASE[insertCode]
                    | (long) Tables.INSERT_BITS[insertCode] << 16
                    | (long) Tables.COPY_BASE[copyCode] << 21
                    | (long) Tables.COPY_BITS[copyCode] << 33
                    | (cell < 2 ? Long.MIN_VALUE : 0L);
        }
        return table;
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
