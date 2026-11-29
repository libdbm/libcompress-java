package org.libdbm.compress.brotli.internal;

import static org.libdbm.compress.internal.Views.INT;

import java.util.Arrays;

/**
 * A hash-chain LZ77 match finder over stream positions. The bytes are held in an array whose first byte is stream
 * position {@code base}, so the streaming encoder can drop old input while the tables keep their positions.
 *
 * <p>When the input size is known, the chain is sized to it: a chain at least as long as the input finds the same
 * matches as a longer one, so the output is the same as without the size.
 */
final class Finder {

    /** Per level 1-11: the most chain entries searched, the match length that stops the search, and laziness. */
    private static final int[] CHAINS = {4, 8, 16, 16, 32, 64, 128, 256, 512, 1024, 4096};
    private static final int[] NICE = {16, 32, 32, 64, 64, 128, 128, 256, 256, 512, 1024};

    /**
     * The largest {@code WBITS} the finder reaches back: a 1MB window. A stream declares no larger one than its
     * matches use, so decoders keep no more history than they need.
     */
    static final int LARGEST = 20;

    /** The shortest match reported. */
    private static final int MINIMUM = 4;

    /** The longest match reported, so a command's copy length stays small. */
    private static final int MAXIMUM = 1 << 16;

    /**
     * The commands found for one meta-block: each inserts {@code inserts[i]} literals, then copies {@code copies[i]}
     * bytes from {@code distances[i]} back. The last may copy 0 (literals only).
     */
    static final class Commands {

        int[] inserts = new int[256];
        int[] copies = new int[256];
        int[] distances = new int[256];
        int count;

        void clear() {
            count = 0;
        }

        void add(final int insert, final int copy, final int distance) {
            if (count == inserts.length) {
                inserts = Arrays.copyOf(inserts, count * 2);
                copies = Arrays.copyOf(copies, count * 2);
                distances = Arrays.copyOf(distances, count * 2);
            }
            inserts[count] = insert;
            copies[count] = copy;
            distances[count] = distance;
            count++;
        }
    }

    private final int chain;
    private final int nice;
    private final boolean lazy;
    private final int window;
    private final int bits;
    private final int hash;

    /** Both tables hold stream positions plus one, so 0, a fresh entry, is empty. */
    private final int[] heads;
    private final int[] links;

    /** The stream position up to which positions are in the tables. */
    private int inserted;

    /** The first position of the current stream; entries before it are from an earlier one, and are ignored. */
    private int floor;

    /** The result of {@link #longest}. */
    private int length;
    private int distance;

    /**
     * A finder for one stream.
     *
     * @param level the level, 1-11
     * @param window {@code WBITS}, 10-24
     * @param size the stream's length, or -1 when it is not known
     */
    Finder(final int level, final int window, final long size) {
        this.chain = CHAINS[level - 1];
        this.nice = NICE[level - 1];
        this.lazy = level > 3;
        this.window = (1 << window) - 16;
        this.bits = bits(window, size);
        this.hash = level < 4 ? 15 : 17;
        this.heads = new int[1 << hash];
        this.links = new int[1 << bits];
    }

    /**
     * The chain size, as bits, of a finder for a stream of {@code size} bytes: enough for the window, up to 1MB, and
     * no more than the stream needs.
     *
     * @param window {@code WBITS}, 10-24
     * @param size the stream's length, or -1 when it is not known
     * @return the chain bits
     */
    static int bits(final int window, final long size) {
        final var most = Math.min(window, LARGEST);
        return size < 0 ? most : Math.min(most, size < 2 ? 1 : 64 - Long.numberOfLeadingZeros(size - 1));
    }

    /**
     * The chain size, as bits.
     *
     * @return the chain bits
     */
    int bits() {
        return bits;
    }

    /**
     * Starts a new stream at {@code position}, past every position already stored: the tables are kept, and their
     * entries end a chain as an empty one does, so the output is the same as from a new finder.
     *
     * @param position the new stream's first position
     */
    void restart(final int position) {
        floor = position;
        inserted = Math.max(inserted, position);
    }

    /**
     * Subtracts {@code delta} from every stored position, so positions stay within 32 bits on long streams.
     * Positions before {@code delta} are forgotten. {@code delta} is a multiple of the chain size, so each entry stays
     * in the slot its new position indexes.
     *
     * @param delta the shift
     */
    void shift(final int delta) {
        for (final var table : new int[][] {heads, links}) {
            for (var i = 0; i < table.length; i++) {
                table[i] = Math.max(0, table[i] - delta);
            }
        }
        inserted = Math.max(0, inserted - delta);
        floor = Math.max(0, floor - delta);
    }

    /**
     * Finds commands for positions {@code [start, end)} of {@code data}, whose first byte is position {@code base},
     * appending them to {@code out}. Bytes before {@code start} (back to {@code base}) are history; matches end
     * before {@code end}. Bytes are valid up to index {@code limit}, which may be past {@code end - base}.
     *
     * @param data the bytes
     * @param limit the end of the valid bytes in {@code data}
     * @param base the stream position of {@code data[0]}; negative once positions were shifted past it
     * @param start the first position to encode
     * @param end the position after the last
     * @param out the commands
     */
    void find(final byte[] data, final int limit, final int base, final int start, final int end,
            final Commands out) {
        final var last = end - MINIMUM;
        var literal = start;
        var position = start;
        while (position <= last) {
            insert(data, limit, base, position);
            longest(data, base, position, end);
            if (length < MINIMUM) {
                position++;
                continue;
            }
            if (lazy && length < nice && position + 1 <= last) {
                final var current = length;
                final var far = distance;
                insert(data, limit, base, position + 1);
                longest(data, base, position + 1, end);
                if (length > current + 1 || (length == current + 1 && distance <= far)) {
                    position++;
                } else {
                    length = current;
                    distance = far;
                }
            }
            out.add(position - literal, length, distance);
            position += length;
            literal = position;
            // Long matches at low levels skip inserting their middle positions.
            if (!lazy && length > 32) {
                inserted = position - 1;
            }
        }
        if (literal < end) {
            out.add(end - literal, 0, 0);
        }
        if (inserted < end - 3) {
            insert(data, limit, base, end - 3);
        }
    }

    private void insert(final byte[] data, final int limit, final int base, final int position) {
        final var mask = (1 << bits) - 1;
        var at = Math.max(inserted, base);
        while (at <= position) {
            if (at - base + 3 >= limit) {
                break;
            }
            final var slot = ((int) INT.get(data, at - base) * 0x1E35A7BD) >>> (32 - hash);
            links[at & mask] = heads[slot];
            heads[slot] = at + 1;
            at++;
        }
        if (at > inserted) {
            inserted = at;
        }
    }

    /** Sets {@link #length} and {@link #distance} to the longest match at stream position {@code position}. */
    private void longest(final byte[] data, final int base, final int position, final int end) {
        final var mask = (1 << bits) - 1;
        final var span = 1 << bits;
        final var reach = Math.min(window, span - 1);
        final var room = Math.min(end - position, MAXIMUM);
        final var at = position - base;
        var best = 0;
        var gap = 0;
        var candidate = links[position & mask] - 1;
        var steps = chain;
        // An empty entry is -1, which a negative base would otherwise accept, and entries before the floor are from
        // an earlier stream.
        final var first = Math.max(base, floor);
        while (candidate >= first && steps-- > 0) {
            final var back = position - candidate;
            if (back > reach) {
                break;
            }
            final var from = candidate - base;
            if (data[from + best] == data[at + best]) {
                final var mismatch = Arrays.mismatch(data, from, from + room, data, at, at + room);
                final var count = mismatch < 0 ? room : mismatch;
                if (count > best) {
                    best = count;
                    gap = back;
                    if (count >= nice || count == room) {
                        break;
                    }
                }
            }
            final var next = links[candidate & mask] - 1;
            if (next >= candidate) {
                break;
            }
            candidate = next;
        }
        length = best;
        distance = gap;
    }
}
