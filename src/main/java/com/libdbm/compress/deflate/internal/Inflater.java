package com.libdbm.compress.deflate.internal;

import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;
import com.libdbm.compress.internal.Matches;

/**
 * Decodes a raw DEFLATE stream (RFC 1951): stored, fixed and dynamic blocks, with table-driven Huffman decoding. The
 * bit buffer is refilled eight bytes at a time; past the end of the input the missing bits read as zeros and are
 * counted apart, so a symbol that reaches into them is caught once per symbol.
 *
 * <p>A partial inflater returns what a truncated stream holds instead of failing: the output of every whole symbol
 * before the input ran out, and the bytes present of a stored block.
 */
public final class Inflater {

    static final int[] ORDER = {16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15};

    private final int[] lengths = new int[320];
    private final int[] order = new int[19];
    private final Huffman alphabet = new Huffman();
    private final Huffman literal = new Huffman();
    private final Huffman distance = new Huffman();
    private final boolean partial;
    private byte[] input;
    private int next;
    private int end;
    private long hold;
    private int count;
    private int extra;
    private int consumed;
    private int mark;
    private boolean truncated;

    /**
     * An inflater that fails on a truncated stream unless {@code partial}.
     *
     * @param partial whether a truncated stream decodes to the bytes it holds
     */
    public Inflater(final boolean partial) {
        this.partial = partial;
    }

    /**
     * Decodes the DEFLATE stream at {@code input[offset, end)} into {@code output} from {@code position}, writing at
     * most {@code capacity} bytes. Decoding stops after the final block; {@link #consumed()} then gives the input it
     * used.
     *
     * @param input the compressed array
     * @param offset the first byte of the stream
     * @param end the end of the available input
     * @param output the destination
     * @param position the first byte written
     * @param capacity the most bytes that may be written
     * @return the number of bytes written
     * @throws Malformed for a malformed stream, a truncated one unless partial, or output beyond {@code capacity}
     */
    public int inflate(final byte[] input, final int offset, final int end, final byte[] output, final int position,
            final int capacity) {
        this.input = input;
        this.next = offset;
        this.end = end;
        this.hold = 0;
        this.count = 0;
        this.extra = 0;
        this.truncated = false;
        try {
            final var limit = position + capacity;
            var op = position;
            var last = false;
            while (!last) {
                mark = op;
                last = bits(1) == 1;
                final var type = bits(2);
                switch (type) {
                    case 0 -> op = stored(output, op, limit, capacity);
                    case 1 -> op = codes(Huffman.LITERALS, Huffman.DISTANCES, output, position, op, limit, capacity);
                    case 2 -> {
                        dynamic();
                        op = codes(literal, distance, output, position, op, limit, capacity);
                    }
                    default -> throw Malformed.format("Invalid block type: " + type);
                }
            }
            consumed = next - ((count - extra) >> 3) - offset;
            return op - position;
        } catch (final Malformed error) {
            if (partial && truncated) {
                consumed = end - offset;
                return mark - position;
            }
            throw error;
        } finally {
            this.input = null;
        }
    }

    /**
     * The input bytes the last {@link #inflate} used, up to the byte after the final block.
     *
     * @return the byte count
     */
    public int consumed() {
        return consumed;
    }

    /** The failure for input that ends before the stream does, after {@code op} bytes of whole symbols. */
    private Malformed ended(final int op) {
        mark = op;
        truncated = true;
        return Malformed.format("Unexpected end of DEFLATE stream");
    }

    private void refill() {
        if (next + 8 <= end) {
            // One 8-byte load: the bits above count it overlaps are the same input bits, so OR-ing them changes
            // nothing.
            hold |= (long) LONG.get(input, next) << count;
            final var bytes = (63 - count) >>> 3;
            next += bytes;
            count += bytes << 3;
            return;
        }
        while (count <= 56 && next < end) {
            hold |= (long) (input[next++] & 0xFF) << count;
            count += 8;
        }
        if (count <= 56) {
            // Past the end: the bits above count are zeros; they are counted in extra, so running into them shows as
            // count < extra.
            extra += 64 - count;
            count = 64;
        }
    }

    private int bits(final int need) {
        if (count < need) {
            refill();
        }
        if (count - extra < need) {
            throw ended(mark);
        }
        final var value = (int) (hold & ((1L << need) - 1));
        hold >>>= need;
        count -= need;
        return value;
    }

    /** Decodes one symbol of a {@link Huffman#PLAIN} table. */
    private int symbol(final Huffman huffman) {
        if (count < 15) {
            refill();
        }
        final var entry = lookup(huffman.table, huffman.root, hold);
        final var used = entry & 0xF;
        if (needs(entry, huffman.longest) > count - extra) {
            throw ended(mark);
        }
        if ((entry & Huffman.EXCEPTION) != 0) {
            throw Malformed.format("Invalid Huffman code");
        }
        hold >>>= used;
        count -= used;
        return entry >>> 16;
    }

    /** The entry for the code at the low bits of {@code hold}, following a link to a subtable. */
    static int lookup(final int[] table, final int root, final long hold) {
        final var entry = table[(int) (hold & ((1L << root) - 1))];
        if ((entry & Huffman.SUBTABLE) == 0) {
            return entry;
        }
        return table[(entry >>> 16) + (int) ((hold >>> root) & ((1L << ((entry >>> 4) & 0xF)) - 1))];
    }

    private int stored(final byte[] output, final int position, final int limit, final int capacity) {
        // Skip to the byte boundary: the bytes still in the bit buffer are given back to the input.
        next -= (count - extra) >> 3;
        hold = 0;
        count = 0;
        extra = 0;
        if (end - next < 4) {
            throw ended(position);
        }
        final var length = (input[next] & 0xFF) | (input[next + 1] & 0xFF) << 8;
        final var complement = (input[next + 2] & 0xFF) | (input[next + 3] & 0xFF) << 8;
        next += 4;
        if ((length ^ complement) != 0xFFFF) {
            throw Malformed.format("Stored block length mismatch");
        }
        if (length > end - next) {
            if (!partial) {
                throw Malformed.format("Stored block extends past end of input");
            }
            final var available = end - next;
            if (available > limit - position) {
                throw Malformed.limit(capacity);
            }
            System.arraycopy(input, next, output, position, available);
            next = end;
            throw ended(position + available);
        }
        if (length > limit - position) {
            throw Malformed.limit(capacity);
        }
        System.arraycopy(input, next, output, position, length);
        next += length;
        return position + length;
    }

    /** Reads a dynamic block's code description into {@code literal} and {@code distance}. */
    private void dynamic() {
        final var literals = bits(5) + 257;
        final var distances = bits(5) + 1;
        final var codes = bits(4) + 4;
        if (literals > 286 || distances > 30) {
            // RFC 1951 allows 286 literal and length codes; 31 and 32 distance codes are unused, and zlib rejects
            // them too.
            throw Malformed.format("Too many length or distance symbols");
        }
        Arrays.fill(order, 0);
        for (var i = 0; i < codes; i++) {
            order[ORDER[i]] = bits(3);
        }
        alphabet.rebuild(order, 0, 19, false, Huffman.PLAIN);
        final var total = literals + distances;
        var filled = 0;
        while (filled < total) {
            final var symbol = symbol(alphabet);
            if (symbol < 16) {
                lengths[filled++] = symbol;
                continue;
            }
            final int value;
            final int repeat;
            if (symbol == 16) {
                if (filled == 0) {
                    throw Malformed.format("Invalid repeat code at start");
                }
                value = lengths[filled - 1];
                repeat = bits(2) + 3;
            } else if (symbol == 17) {
                value = 0;
                repeat = bits(3) + 3;
            } else {
                // 18: the code-length alphabet has 19 symbols.
                value = 0;
                repeat = bits(7) + 11;
            }
            if (repeat > total - filled) {
                throw Malformed.format("Run-length code overruns code-length table");
            }
            Arrays.fill(lengths, filled, filled + repeat, value);
            filled += repeat;
        }
        literal.rebuild(lengths, 0, literals, false, Huffman.LITERALS_KIND);
        distance.rebuild(lengths, literals, distances, false, Huffman.DISTANCES_KIND);
    }

    /**
     * Decodes one block's symbols. While at least 16 input bytes and room for a 258-byte match remain, symbols are
     * decoded without checking for the end of the input or of the output: the bit buffer is refilled without a
     * branch, and up to three literals are taken per refill. Near either end, each symbol is checked.
     */
    private int codes(final Huffman literals, final Huffman distances, final byte[] output, final int start,
            final int position, final int limit, final int capacity) {
        final var table = literals.table;
        final var root = literals.root;
        final var near = distances.table;
        final var reach = distances.root;
        final var safe = end - 16;
        final var room = limit - 258 - 32;
        var op = position;
        while (true) {
            if (next <= safe && op <= room) {
                // Here extra is 0: it is set only once fewer than 8 input bytes remain.
                hold |= (long) LONG.get(input, next) << count;
                next += (63 - count) >>> 3;
                count |= 56;
                var entry = lookup(table, root, hold);
                if (entry < 0) {
                    var used = entry & 0xF;
                    hold >>>= used;
                    count -= used;
                    output[op++] = (byte) (entry >>> 16);
                    entry = lookup(table, root, hold);
                    if (entry < 0) {
                        used = entry & 0xF;
                        hold >>>= used;
                        count -= used;
                        output[op++] = (byte) (entry >>> 16);
                        entry = lookup(table, root, hold);
                        if (entry < 0) {
                            used = entry & 0xF;
                            hold >>>= used;
                            count -= used;
                            output[op++] = (byte) (entry >>> 16);
                            continue;
                        }
                    }
                    if (count < 48) {
                        // The refill adds bits above count only, so the bits entry was looked up from are unchanged.
                        hold |= (long) LONG.get(input, next) << count;
                        next += (63 - count) >>> 3;
                        count |= 56;
                    }
                }
                if ((entry & Huffman.EXCEPTION) != 0) {
                    if ((entry & Huffman.END) != 0) {
                        final var used = entry & 0xF;
                        hold >>>= used;
                        count -= used;
                        return op;
                    }
                    throw invalid(entry);
                }
                final var length = value(entry);
                final var link = lookup(near, reach, hold);
                if ((link & Huffman.EXCEPTION) != 0) {
                    throw far(link);
                }
                final var distance = value(link);
                if (distance > op - start) {
                    throw Malformed.format("Distance exceeds output size: distance=" + distance + ", outputLength="
                            + (op - start));
                }
                op = Matches.copy(output, op, distance, length, limit);
                continue;
            }
            if (count < 48) {
                refill();
            }
            final var entry = lookup(table, root, hold);
            final var used = entry & 0xF;
            if (needs(entry, literals.longest) > count - extra) {
                throw ended(op);
            }
            if ((entry & (Huffman.EXCEPTION | Huffman.END)) == Huffman.EXCEPTION) {
                throw invalid(entry);
            }
            if (entry < 0) {
                if (op == limit) {
                    throw Malformed.limit(capacity);
                }
                hold >>>= used;
                count -= used;
                output[op++] = (byte) (entry >>> 16);
                continue;
            }
            if ((entry & Huffman.END) != 0) {
                hold >>>= used;
                count -= used;
                return op;
            }
            final var length = value(entry);
            final var link = lookup(near, reach, hold);
            if (needs(link, distances.longest) > count - extra) {
                throw ended(op);
            }
            if ((link & Huffman.EXCEPTION) != 0) {
                throw far(link);
            }
            final var distance = value(link);
            if (length > limit - op) {
                throw Malformed.limit(capacity);
            }
            if (distance > op - start) {
                throw Malformed.format("Distance exceeds output size: distance=" + distance + ", outputLength="
                        + (op - start));
            }
            op = Matches.copy(output, op, distance, length, limit);
        }
    }

    /**
     * The input bits {@code entry} takes: its code and extra bits, or {@code longest}, the table's longest code, for
     * an unassigned code, whose own length is not known. Fewer real bits than this means the input ended inside the
     * code, whatever it decodes to.
     */
    private static int needs(final int entry, final int longest) {
        final var used = entry & 0xF;
        if (used == 0) {
            return longest;
        }
        return (entry & Huffman.EXCEPTION) != 0 || entry < 0 ? used : used + ((entry >>> 4) & 0xF);
    }

    /** Takes the code and extra bits of a length or distance {@code entry} and returns its value. */
    private int value(final int entry) {
        final var used = entry & 0xF;
        final var more = (entry >>> 4) & 0xF;
        final var value = (entry >>> 16) + (int) ((hold >>> used) & ((1L << more) - 1));
        hold >>>= used + more;
        count -= used + more;
        return value;
    }

    static Malformed invalid(final int entry) {
        return (entry & 0xF) == 0 ? Malformed.format("Invalid Huffman code")
                : Malformed.format("Invalid literal/length symbol: " + (entry >>> 16));
    }

    static Malformed far(final int link) {
        return (link & 0xF) == 0 ? Malformed.format("Invalid Huffman code")
                : Malformed.format("Invalid distance code: " + (link >>> 16));
    }
}
