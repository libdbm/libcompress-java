package com.libdbm.compress.deflate.internal;

import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;

/**
 * The DEFLATE match finder: hash chains with zlib's per-level settings, greedy at levels 1-3 and lazy at 4-9. Each
 * token is packed in an {@code int}: a literal is its byte value, a match {@code distance << 9 | length}.
 */
public final class LZ77 {

    /** The window: matches reach back at most this far. */
    public static final int WINDOW = 32768;

    private static final int HASH = 1 << 15;
    private static final int SHIFT = 5;
    private static final int MIN_MATCH = 3;
    private static final int MAX_MATCH = 258;
    private static final int FAR = 4096;

    /** zlib's settings per level: good, lazy, nice, chain; levels 1-3 are greedy. */
    private static final int[][] CONFIGS = {{4, 4, 8, 4}, {4, 5, 16, 8}, {4, 6, 32, 32}, {4, 4, 16, 16},
        {8, 16, 32, 32}, {8, 16, 128, 128}, {8, 32, 128, 256}, {32, 128, 258, 1024}, {32, 258, 258, 4096}};

    private final int good;
    private final int lazy;
    private final int nice;
    private final int chain;
    private final boolean fast;
    private final int[] head = new int[HASH];
    private final int[] previous = new int[WINDOW];
    private int[] tokens = new int[0];
    private int length;
    private int distance;
    private int count;

    /**
     * A finder at {@code level}.
     *
     * @param level the compression level, 1-9
     */
    public LZ77(final int level) {
        final var config = CONFIGS[level - 1];
        this.good = config[0];
        this.lazy = config[1];
        this.nice = config[2];
        this.chain = config[3];
        this.fast = level <= 3;
        reset();
    }

    /**
     * Forgets all history. Only the heads are cleared: a link in {@code previous} is read only from a position that
     * a head or another link led to, and each of those was written since the reset.
     */
    public void reset() {
        Arrays.fill(head, -1);
    }

    /**
     * The tokens of the last {@link #tokenize}, valid until the next call.
     *
     * @return the token buffer
     */
    public int[] tokens() {
        return tokens;
    }

    /**
     * The number of tokens of the last {@link #tokenize}.
     *
     * @return the count
     */
    public int count() {
        return count;
    }

    /**
     * Inserts the positions {@code [start, stop)} into the hash chains without matching them.
     *
     * @param data the input
     * @param start the first position
     * @param stop the end of the positions
     * @param end the end of the input
     */
    public void insert(final byte[] data, final int start, final int stop, final int end) {
        for (var i = start; i < stop; i++) {
            insert(data, i, end);
        }
    }

    /**
     * Tokenizes {@code data[start, limit)}; the last match may run past {@code limit}, up to {@code end}.
     *
     * @param data the input
     * @param start the first position
     * @param limit the position at which no new token starts
     * @param end the end of the input
     * @return the position after the last token
     */
    public int tokenize(final byte[] data, final int start, final int limit, final int end) {
        if (tokens.length < limit - start) {
            tokens = new int[limit - start];
        }
        return fast ? greedy(data, start, limit, end) : lazy(data, start, limit, end);
    }

    private int greedy(final byte[] data, final int start, final int limit, final int end) {
        count = 0;
        var position = start;
        while (position < limit) {
            final var candidate = insert(data, position, end);
            if (candidate >= 0 && find(data, position, candidate, MIN_MATCH - 1, chain, end)) {
                tokens[count++] = distance << 9 | length;
                final var stop = position + length;
                if (length <= lazy) {
                    insert(data, position + 1, stop, end);
                }
                position = stop;
            } else {
                tokens[count++] = data[position] & 0xFF;
                position++;
            }
        }
        return position;
    }

    private int lazy(final byte[] data, final int start, final int limit, final int end) {
        count = 0;
        var position = start;
        var pending = false;
        var current = MIN_MATCH - 1;
        var away = 0;
        while (position < limit) {
            final var candidate = insert(data, position, end);
            final var before = current;
            final var back = away;
            current = MIN_MATCH - 1;
            if (candidate >= 0 && before < lazy) {
                final var depth = before >= good ? chain >> 2 : chain;
                final var floor = Math.max(before, MIN_MATCH - 1);
                if (find(data, position, candidate, floor, depth, end)) {
                    current = length;
                    away = distance;
                    if (current == MIN_MATCH && away > FAR) {
                        current = MIN_MATCH - 1;
                    }
                }
            }
            if (before >= MIN_MATCH && current <= before) {
                tokens[count++] = back << 9 | before;
                final var stop = position - 1 + before;
                insert(data, position + 1, stop, end);
                position = stop;
                pending = false;
                current = MIN_MATCH - 1;
            } else {
                if (pending) {
                    tokens[count++] = data[position - 1] & 0xFF;
                }
                pending = true;
                position++;
            }
        }
        if (pending) {
            if (current >= MIN_MATCH) {
                tokens[count++] = away << 9 | current;
                final var stop = position - 1 + current;
                insert(data, position, stop, end);
                position = stop;
            } else {
                tokens[count++] = data[position - 1] & 0xFF;
            }
        }
        return position;
    }

    private boolean find(final byte[] data, final int position, final int first, final int floor, final int depth,
            final int end) {
        final var most = Math.min(MAX_MATCH, end - position);
        final var enough = Math.min(nice, most);
        var best = floor;
        var candidate = first;
        var left = depth;
        var found = false;
        while (candidate >= 0 && left-- > 0 && best < most) {
            final var away = position - candidate;
            if (away > WINDOW) {
                break;
            }
            if (data[candidate + best] == data[position + best] && data[candidate] == data[position]) {
                final var size = extend(data, candidate, position, most);
                if (size > best) {
                    best = size;
                    length = size;
                    distance = away;
                    found = true;
                    if (size >= enough) {
                        break;
                    }
                }
            }
            final var next = previous[candidate & (WINDOW - 1)];
            // A slot overwritten by a newer position ends the chain.
            if (next >= candidate) {
                break;
            }
            candidate = next;
        }
        return found;
    }

    /**
     * The length of the match at {@code candidate} and {@code position}, whose first byte is equal, up to
     * {@code most}. It compares 8 bytes at a time while 8 remain below {@code most}: the first differing byte is the
     * lowest set byte of the XOR, little-endian. The rest are compared one at a time, so the length is the same as a
     * byte compare's. It is separate from {@link #find} to keep that loop small.
     */
    private static int extend(final byte[] data, final int candidate, final int position, final int most) {
        var size = 1;
        while (size <= most - 8) {
            final var difference = (long) LONG.get(data, candidate + size) ^ (long) LONG.get(data, position + size);
            if (difference != 0) {
                return size + (Long.numberOfTrailingZeros(difference) >>> 3);
            }
            size += 8;
        }
        while (size < most && data[candidate + size] == data[position + size]) {
            size++;
        }
        return size;
    }

    private int insert(final byte[] data, final int position, final int end) {
        if (position + MIN_MATCH > end) {
            return -1;
        }
        final var hash = ((data[position] & 0xFF) << (SHIFT * 2) ^ (data[position + 1] & 0xFF) << SHIFT
                ^ (data[position + 2] & 0xFF)) & (HASH - 1);
        final var candidate = head[hash];
        previous[position & (WINDOW - 1)] = candidate;
        head[hash] = position;
        return candidate;
    }
}
