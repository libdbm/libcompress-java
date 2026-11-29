package org.libdbm.compress.zstd.internal;

import static org.libdbm.compress.internal.Views.INT;
import static org.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;

/**
 * The Zstd match finder: hash chains searched {@code depth} candidates deep for the longest match of at least
 * {@code min} bytes, with two further properties:
 *
 * <ul>
 *   <li>The repeat offsets are tracked exactly as the decoder updates them, are tried at every position, and a match
 *       at a repeat offset is coded as a repeat. Each sequence holds its RFC 8878 {@code Offset_Value}.</li>
 *   <li>In frame mode ({@link #prepare} then {@link #next}) the tables persist across the blocks of a frame, so
 *       matches reach into earlier blocks. Stream mode ({@link #stream}, {@link #next} and {@link #slide}) keeps
 *       them too, over a buffer the stream slides through.</li>
 * </ul>
 *
 * <p>Positions are counted from {@code base}. The sequences found are kept in reused arrays, valid until the next
 * call.
 */
final class Finder {

    private static final int MULTIPLIER = (int) 2654435761L;
    private static final int HASH_LIMIT = 17;
    private static final int MAX_OFFSET = 1 << 22;
    private static final int MAX_MATCH = 65536;

    private final int depth;
    private final int chain;
    private final int min;
    private final int nice;
    private final int strength;
    private final boolean fast;
    private int[] longs = new int[0];
    private int[] shorts = new int[0];
    private int longShift;
    private int shortShift;
    private int[] heads = new int[0];
    private int[] chains = new int[0];
    private int[] ring = new int[0];
    private int shift;
    private int mask;
    private int span;
    private int links;
    private int reach = MAX_OFFSET;
    private byte[] data;
    private int base;
    private int size;
    private int found;
    private int rep0;
    private int rep1;
    private int rep2;
    private int saved0;
    private int saved1;
    private int saved2;

    /** The {@code Offset_Value} of each sequence: 1-3 for a repeat offset, the distance plus 3 otherwise. */
    int[] offsets = new int[0];

    /** The match length of each sequence. */
    int[] lengths = new int[0];

    /** The literal run before each sequence. */
    int[] runs = new int[0];

    /** The number of sequences. */
    int count;

    /**
     * A finder searching {@code depth} candidates for matches of at least {@code min} bytes, stopping once one
     * reaches {@code nice} bytes.
     *
     * @param depth the chain search depth
     * @param min the shortest match
     * @param nice the match length that ends a search
     * @param strength how fast the search skips ahead after misses: the step is
     *     {@code ((position - anchor) >> strength) + 1}; 31 for none
     * @param fast whether to search two single-entry hash tables (8 and 5 bytes) instead of chains, as zstd's
     *     double-fast strategy does
     * @param chain the chain size as bits: how far back, in positions, a chain can lead
     */
    Finder(final int depth, final int min, final int nice, final int strength, final boolean fast,
            final int chain) {
        this.depth = depth;
        this.chain = chain;
        this.min = min;
        this.nice = nice;
        this.strength = strength;
        this.fast = fast;
    }

    /** Starts a frame: the decoder's initial repeat offsets 1, 4 and 8. */
    void start() {
        rep0 = 1;
        rep1 = 4;
        rep2 = 8;
    }

    /** Remembers the repeat offsets before a block, for {@link #restore()}. */
    void save() {
        saved0 = rep0;
        saved1 = rep1;
        saved2 = rep2;
    }

    /**
     * The repeat offsets saved by {@link #save()}, as a decoder would hold them before the block.
     *
     * @return rep0, rep1 and rep2
     */
    int[] saved() {
        return new int[] {saved0, saved1, saved2};
    }

    /** Undoes a block's repeat offset updates: the block is written raw or RLE, which the decoder does not track. */
    void restore() {
        rep0 = saved0;
        rep1 = saved1;
        rep2 = saved2;
    }

    /**
     * Starts frame mode over {@code data[base, base + total)}: the tables are sized for the frame and persist across
     * {@link #next} calls.
     *
     * @param data the input
     * @param base the frame's first byte
     * @param total the frame's length
     */
    void prepare(final byte[] data, final int base, final int total) {
        this.data = data;
        this.base = base;
        this.reach = MAX_OFFSET;
        configure(total);
        start();
    }

    /**
     * Starts stream mode over {@code buffer}, which the stream slides through: the tables are sized for it and persist
     * across {@link #next} calls, and matches reach less than {@code window} back.
     *
     * @param buffer the stream's buffer, position 0 at its start
     * @param window the frame's window size
     */
    void stream(final byte[] buffer, final int window) {
        this.data = buffer;
        this.base = 0;
        this.reach = window;
        configure(buffer.length);
        start();
    }

    /**
     * Moves every position back by {@code shift}, after the stream moved its buffer's last bytes to the front:
     * positions before {@code shift} are forgotten.
     *
     * @param shift how far the bytes moved
     */
    void slide(final int shift) {
        if (fast) {
            rebase(longs, 1 << (64 - longShift), shift);
            rebase(shorts, 1 << (64 - shortShift), shift);
            return;
        }
        rebase(heads, mask + 1, shift);
        // The chains are a ring indexed by position: each link moves to its position's new slot.
        if (ring.length < span) {
            ring = new int[span];
        }
        for (var i = 0; i < span; i++) {
            final var link = chains[i];
            ring[(i - shift) & links] = link >= shift ? link - shift : -1;
        }
        final var swap = chains;
        chains = ring;
        ring = swap;
    }

    private static void rebase(final int[] table, final int count, final int shift) {
        for (var i = 0; i < count; i++) {
            final var position = table[i];
            table[i] = position >= shift ? position - shift : -1;
        }
    }

    /**
     * Finds the sequences of {@code data[base + from, base + end)} in frame or stream mode; earlier blocks are already
     * in the tables.
     *
     * @param from the first position of the block
     * @param end the end of the block
     * @return the position of the trailing literals, which run to {@code end}
     */
    int next(final int from, final int end) {
        reserve(from, end);
        if (end - from < min) {
            return from;
        }
        return search(from, end);
    }

    private void reserve(final int from, final int end) {
        final var capacity = (end - from) / min + 1;
        if (offsets.length < capacity) {
            offsets = new int[capacity];
            lengths = new int[capacity];
            runs = new int[capacity];
        }
        count = 0;
    }

    private void configure(final int total) {
        final var bits = Math.max(8, 32 - Integer.numberOfLeadingZeros(Math.max(1, total - 1)));
        final var log = Math.min(HASH_LIMIT, bits);
        shift = 32 - log;
        mask = (1 << log) - 1;
        span = 1 << Math.min(chain, bits);
        links = span - 1;
        if (!fast) {
            if (heads.length <= mask) {
                heads = new int[mask + 1];
            }
            if (chains.length < span) {
                chains = new int[span];
            }
            Arrays.fill(heads, 0, mask + 1, -1);
            Arrays.fill(chains, 0, span, -1);
        } else {
            final var wide = Math.min(17, bits);
            final var narrow = Math.min(16, bits);
            longShift = 64 - wide;
            shortShift = 64 - narrow;
            if (longs.length < 1 << wide) {
                longs = new int[1 << wide];
            }
            if (shorts.length < 1 << narrow) {
                shorts = new int[1 << narrow];
            }
            Arrays.fill(longs, 0, 1 << wide, -1);
            Arrays.fill(shorts, 0, 1 << narrow, -1);
        }
    }

    private int search(final int from, final int end) {
        size = end;
        if (fast) {
            return quick(from, end);
        }
        var position = from;
        var anchor = from;
        final var limit = end - min;
        while (position <= limit) {
            var best = longest(position);
            var distance = found;
            insert(position);
            if (best < min) {
                position += ((position - anchor) >> strength) + 1;
                continue;
            }
            // Lazy matching, scored as zstd does: a match at the next position must beat this one's gain, with a bonus
            // for keeping the current byte out of the literals.
            while (best < nice && position + 1 <= limit) {
                final var later = longest(position + 1);
                if (later < min || gain(later, found) <= gain(best, distance) + 4) {
                    break;
                }
                position++;
                insert(position);
                best = later;
                distance = found;
            }
            emit(distance, best, position - anchor);
            for (var i = 1; i < best && position + i <= limit; i++) {
                update(position + i);
            }
            position += best;
            anchor = position;
        }
        return anchor;
    }

    /**
     * The best match at {@code position} by {@link #gain}: hash chain candidates, then the repeat offsets. The match's
     * distance is left in {@link #found}.
     */
    private int longest(final int position) {
        var best = 0;
        var distance = 0;
        if (position + 3 < size) {
            final var word = (int) INT.get(data, base + position);
            var candidate = heads[hash(position)];
            var tried = 0;
            while (candidate >= 0 && position - candidate < reach && tried < depth) {
                if ((int) INT.get(data, base + candidate) == word) {
                    final var length = match(candidate, position);
                    if (length > best && (best == 0 || gain(length, position - candidate) > gain(best, distance))) {
                        best = length;
                        distance = position - candidate;
                        if (length >= nice) {
                            break;
                        }
                    }
                }
                final var next = chains[candidate & links];
                if (next >= candidate) {
                    break;
                }
                candidate = next;
                tried++;
            }
            // A match at a repeat offset costs only a code: take it when it is as long as the best.
            final var mask = min == 3 ? 0xFFFFFF : 0xFFFFFFFF;
            final var wanted = word & mask;
            for (var index = 0; index < 3; index++) {
                final var repeat = index == 0 ? rep0 : index == 1 ? rep1 : rep2;
                if (repeat <= position && repeat != distance
                        && ((int) INT.get(data, base + position - repeat) & mask) == wanted) {
                    final var length = match(position - repeat, position);
                    if (length >= min && (best == 0 || 4 * length - 1 >= gain(best, distance))) {
                        best = length;
                        distance = repeat;
                    }
                }
            }
        }
        found = distance;
        return best;
    }

    /** The worth of a match, as zstd's lazy search scores it: four per byte, less the bits of its offset. */
    private int gain(final int length, final int distance) {
        if (distance == rep0 || distance == rep1 || distance == rep2) {
            return 4 * length - 1;
        }
        return 4 * length - (31 - Integer.numberOfLeadingZeros(distance + 3));
    }

    /** Adds {@code position} to the head of its hash chain. */
    private void insert(final int position) {
        final var hash = hash(position);
        final var previous = heads[hash];
        chains[position & links] = previous >= 0 && position - previous < span ? previous : -1;
        heads[hash] = position;
    }

    private static final long PRIME8 = 0xCF1BBCDCB7A56463L;
    private static final long PRIME5 = 889523592379L;

    /** Inserts {@code position} into the two fast tables, hashed on 8 and 5 bytes. */
    private void remember(final int position) {
        if (position + 8 <= size) {
            final var word = (long) LONG.get(data, base + position);
            longs[(int) ((word * PRIME8) >>> longShift)] = position;
            shorts[(int) (((word << 24) * PRIME5) >>> shortShift)] = position;
        }
    }

    /**
     * The double-fast search: at each position the 8-byte table's candidate, then the 4-byte one, then a repeat at the
     * next position; greedy, skipping ahead faster the longer no match is found.
     */
    private int quick(final int from, final int end) {
        var position = from;
        var anchor = from;
        final var limit = end - 8;
        while (position <= limit) {
            final var eight = (long) LONG.get(data, base + position);
            final var four = (int) eight;
            final var wide = (int) ((eight * PRIME8) >>> longShift);
            final var narrow = (int) (((eight << 24) * PRIME5) >>> shortShift);
            final var far = longs[wide];
            final var near = shorts[narrow];
            longs[wide] = position;
            shorts[narrow] = position;
            var start = position;
            var best = 0;
            var distance = 0;
            final var next = position + 1;
            // Bytes 1-4 of the word are the four bytes at the next position.
            if (rep0 <= next && (int) (eight >>> 8) == (int) INT.get(data, base + next - rep0)) {
                best = match(next - rep0, next);
                distance = rep0;
                start = next;
            } else if (far >= 0 && position - far < reach && (long) LONG.get(data, base + far) == eight) {
                best = match(far, position);
                distance = position - far;
            } else if (near >= 0 && position - near < reach && (int) INT.get(data, base + near) == four) {
                best = match(near, position);
                distance = position - near;
                // A short match: prefer a long one starting at the next position, as zstd does.
                if (next <= limit) {
                    final var after = (long) LONG.get(data, base + next);
                    final var slot = (int) ((after * PRIME8) >>> longShift);
                    final var later = longs[slot];
                    longs[slot] = next;
                    if (later >= 0 && next - later < reach && (long) LONG.get(data, base + later) == after) {
                        final var length = match(later, next);
                        if (length > best) {
                            best = length;
                            distance = next - later;
                            start = next;
                        }
                    }
                }
            }
            if (best >= min) {
                // Extend the match backwards over the literals before it.
                while (start > anchor && start - distance > 0
                        && data[base + start - 1] == data[base + start - 1 - distance]) {
                    start--;
                    best++;
                }
            }
            if (best < min) {
                position += ((position - anchor) >> strength) + 1;
                continue;
            }
            emit(distance, best, start - anchor);
            var stop = start + best;
            // Insert a couple of positions inside the match, as zstd does, rather than every one.
            if (start + 2 <= limit) {
                remember(start + 2);
            }
            if (stop - 2 > start + 2 && stop - 2 <= limit) {
                remember(stop - 2);
            }
            if (stop - 1 > start + 2 && stop - 1 <= limit) {
                remember(stop - 1);
            }
            // A match right after a match at the previous offset costs only a code: take them while they last.
            while (stop <= limit && rep1 <= stop
                    && (int) INT.get(data, base + stop) == (int) INT.get(data, base + stop - rep1)) {
                final var length = match(stop - rep1, stop);
                if (length < min) {
                    break;
                }
                remember(stop);
                emit(rep1, length, 0);
                stop += length;
            }
            position = stop;
            anchor = stop;
        }
        return anchor;
    }

    /** Adds a sequence, coding its offset as a repeat where it is one, and updates the repeat offsets. */
    private void emit(final int distance, final int length, final int run) {
        final int value;
        if (run > 0) {
            value = distance == rep0 ? 1 : distance == rep1 ? 2 : distance == rep2 ? 3 : distance + 3;
        } else {
            value = distance == rep1 ? 1 : distance == rep2 ? 2 : distance == rep0 - 1 ? 3 : distance + 3;
        }
        if (value > 3) {
            rep2 = rep1;
            rep1 = rep0;
            rep0 = distance;
        } else {
            final var index = value - 1 + (run == 0 ? 1 : 0);
            if (index == 1) {
                rep1 = rep0;
                rep0 = distance;
            } else if (index >= 2) {
                rep2 = rep1;
                rep1 = rep0;
                rep0 = distance;
            }
        }
        offsets[count] = value;
        lengths[count] = length;
        runs[count] = run;
        count++;
    }

    private int hash(final int position) {
        if (position + 3 >= size) {
            return 0;
        }
        return (((int) INT.get(data, base + position) * MULTIPLIER) >>> shift) & mask;
    }

    private void update(final int position) {
        if (fast) {
            remember(position);
        } else {
            insert(position);
        }
    }

    private int match(final int source, final int current) {
        final var most = Math.min(size - current, MAX_MATCH);
        if (most >= 8) {
            final var difference = (long) LONG.get(data, base + source) ^ (long) LONG.get(data, base + current);
            if (difference != 0) {
                return Long.numberOfTrailingZeros(difference) >>> 3;
            }
        }
        final var from = base + source;
        final var to = base + current;
        final var mismatch = Arrays.mismatch(data, from, from + most, data, to, to + most);
        return mismatch < 0 ? most : mismatch;
    }

    /**
     * The literals of the last search: each sequence's run, then the trailing literals.
     *
     * @param data the input
     * @param base the position counted as 0
     * @param from the first encoded position
     * @param trailing the position of the trailing literals
     * @param end the end of the input
     * @param output where the literals go, large enough for {@code end - from} bytes
     * @return the number of literals
     */
    int literals(final byte[] data, final int base, final int from, final int trailing, final int end,
            final byte[] output) {
        var source = from;
        var target = 0;
        for (var i = 0; i < count; i++) {
            final var run = runs[i];
            System.arraycopy(data, base + source, output, target, run);
            target += run;
            source += run + lengths[i];
        }
        System.arraycopy(data, base + trailing, output, target, end - trailing);
        return target + end - trailing;
    }
}
