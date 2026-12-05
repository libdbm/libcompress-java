package com.libdbm.compress.snappy.internal;

import static com.libdbm.compress.internal.Views.INT;
import static com.libdbm.compress.internal.Views.LONG;

import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;
import com.libdbm.compress.internal.Matches;
import com.libdbm.compress.internal.Varint;

/**
 * The Snappy raw block decoder: it reads the declared length, rejects one the body cannot produce, and decodes exactly
 * that many bytes. It reads 1-, 2- and 4-byte copy offsets.
 */
public final class Decoder extends BlockDecompressor {

    /** Input the fast loop keeps before the end: a 60-byte literal (61 bytes) plus a 4-byte copy (5 bytes) and word slack. */
    private static final int INPUT_SLACK = 70;

    /**
     * Output the fast loop keeps before the end: a 60-byte literal followed immediately by a 64-byte copy written in
     * 16-byte chunks writes at most 60 + 64 + 15 = 139 bytes.
     */
    private static final int OUTPUT_SLACK = 139;

    /**
     * Branchless copy tag table indexed by the tag byte: bits 0-31 hold the little-endian offset mask (0xFF, 0xFFFF or
     * 0xFFFFFFFF), bits 32-38 the copy length (1-64), and bits 48-58 the high offset bits for 1-byte copies.
     */
    private static final long[] COPY = table();

    private static long[] table() {
        final var table = new long[256];
        for (var tag = 0; tag < 256; tag++) {
            final var kind = tag & 3;
            if (kind == 1) {
                final var length = 4 + ((tag >>> 2) & 7);
                final var high = (tag & 0xE0) << 3;
                table[tag] = 0xFFL | (long) length << 32 | (long) high << 48;
            } else if (kind == 2) {
                final var length = (tag >>> 2) + 1;
                table[tag] = 0xFFFFL | (long) length << 32;
            } else if (kind == 3) {
                final var length = (tag >>> 2) + 1;
                table[tag] = 0xFFFF_FFFFL | (long) length << 32;
            }
        }
        return table;
    }

    /**
     * A decoder whose output never exceeds {@code limit} bytes.
     *
     * @param limit the decode limit
     */
    public Decoder(final long limit) {
        super(limit);
    }

    /**
     * The declared uncompressed length of a raw block, for sizing its output, capped at what the body can expand to
     * so a corrupt prefix cannot force a large allocation.
     *
     * @param input the block
     * @return the declared length within the maximum expansion, or 0 when the prefix is invalid
     */
    public static int hint(final byte[] input) {
        try {
            final var packed = Varint.read(input, 0, input.length, 5);
            final var expansion = (input.length - Varint.size(packed)) * 64L / 3;
            return (int) Math.min(Math.min(Varint.value(packed), expansion), Blocks.MAX);
        } catch (final Malformed invalid) {
            return 0;
        }
    }

    @Override
    protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position, final int capacity) {
        return block(input, offset, offset + length, output, position, capacity, limit());
    }

    /**
     * Decodes the raw block {@code input[offset, end)} into {@code output} from {@code position}.
     *
     * @param input the compressed array
     * @param offset the first byte of the block
     * @param end the end of the block
     * @param output the destination
     * @param position the first byte written
     * @param capacity the most bytes that may be written
     * @return the number of bytes written
     */
    static int block(final byte[] input, final int offset, final int end, final byte[] output, final int position,
            final int capacity) {
        return block(input, offset, end, output, position, capacity, Long.MAX_VALUE);
    }

    /**
     * {@link #block(byte[], int, int, byte[], int, int)}, where a declared length above {@code ceiling}, the codec's
     * limit, fails as beyond the limit rather than beyond the capacity, so no larger buffer is tried.
     *
     * @param input the compressed array
     * @param offset the first byte of the block
     * @param end the end of the block
     * @param output the destination
     * @param position the first byte written
     * @param capacity the most bytes that may be written
     * @param ceiling the codec's limit
     * @return the number of bytes written
     */
    static int block(final byte[] input, final int offset, final int end, final byte[] output, final int position,
            final int capacity, final long ceiling) {
        if (end == offset) {
            throw Malformed.format("Cannot decompress empty input");
        }
        final long packed;
        try {
            packed = Varint.read(input, offset, end, 5);
        } catch (final Malformed error) {
            throw Malformed.format("Invalid Snappy length prefix. " + error.getMessage());
        }
        final var declared = Varint.value(packed);
        var ip = offset + Varint.size(packed);
        if (declared > 0xFFFF_FFFFL) {
            throw Malformed.format("Snappy length prefix exceeds 32 bits");
        }
        if (declared > ceiling) {
            throw Malformed.exceeded(ceiling);
        }
        // Reject a declared length the body cannot produce before checking caller capacity or growing buffers.
        final var expansion = (end - ip) * 64L / 3;
        if (declared > expansion) {
            throw Malformed.format("Declared length " + declared + " exceeds the maximum expansion (" + expansion
                    + ") of " + (end - ip) + " bytes");
        }
        if (declared > capacity) {
            throw Malformed.limit(capacity);
        }
        final var size = (int) declared;
        final var limit = position + size;
        final var near = end - INPUT_SLACK;
        final var full = limit - OUTPUT_SLACK;
        var op = position;
        while (ip < end) {
            if (ip <= near && op <= full) {
                final var stop = fast(input, ip, near, output, position, op, full);
                ip = (int) (stop >>> 32);
                op = (int) stop;
                if (ip >= end) {
                    break;
                }
            }
            final var tag = input[ip] & 0xFF;
            final int length;
            final int distance;
            switch (tag & 3) {
                case 0 -> {
                    var literal = tag >>> 2;
                    ip++;
                    if (literal >= 60) {
                        final var bytes = literal - 59;
                        if (ip + bytes > end) {
                            throw Malformed.format("Truncated literal length at offset " + ip);
                        }
                        literal = 0;
                        for (var i = 0; i < bytes; i++) {
                            literal |= (input[ip + i] & 0xFF) << (8 * i);
                        }
                        ip += bytes;
                    }
                    final var count = Integer.toUnsignedLong(literal) + 1;
                    if (count > end - ip) {
                        throw Malformed.format("Literal extends past end of input");
                    }
                    if (count > limit - op) {
                        throw Malformed.format("Literal write exceeds output buffer");
                    }
                    final var run = (int) count;
                    System.arraycopy(input, ip, output, op, run);
                    ip += run;
                    op += run;
                    continue;
                }
                case 1 -> {
                    if (ip + 2 > end) {
                        throw Malformed.format("Truncated copy tag at offset " + ip);
                    }
                    length = 4 + ((tag >> 2) & 7);
                    distance = ((tag & 0xE0) << 3) | (input[ip + 1] & 0xFF);
                    ip += 2;
                }
                case 2 -> {
                    if (ip + 3 > end) {
                        throw Malformed.format("Truncated copy tag at offset " + ip);
                    }
                    length = (tag >> 2) + 1;
                    distance = (input[ip + 1] & 0xFF) | (input[ip + 2] & 0xFF) << 8;
                    ip += 3;
                }
                default -> {
                    if (ip + 5 > end) {
                        throw Malformed.format("Truncated copy tag at offset " + ip);
                    }
                    length = (tag >> 2) + 1;
                    final var wide = Integer.toUnsignedLong((int) INT.get(input, ip + 1));
                    distance = wide > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) wide;
                    ip += 5;
                }
            }
            if (distance == 0 || distance > op - position) {
                throw Malformed.format("Invalid offset: " + distance + " at position " + (op - position));
            }
            if (length > limit - op) {
                throw Malformed.format("Copy write exceeds output buffer");
            }
            op = Matches.copy(output, op, distance, length, limit);
        }
        if (op != limit) {
            throw Malformed.format("Decompressed size mismatch: expected " + size + ", got " + (op - position));
        }
        return size;
    }
    /**
     * Decodes elements while at least {@link #INPUT_SLACK} input bytes and {@link #OUTPUT_SLACK} output bytes remain:
     * no element there can read or write past either buffer, so only a copy's offset is checked. It stops at a
     * literal of more than 60 bytes, which carries extra length bytes, or near either end; the caller's checked path
     * takes those.
     *
     * @return the input position in the high 32 bits and the output position in the low 32
     */
    private static long fast(final byte[] input, final int start, final int near, final byte[] output,
            final int position, final int first, final int full) {
        final var table = COPY;
        var ip = start;
        var op = first;
        while (ip <= near && op <= full) {
            var word = (long) LONG.get(input, ip);
            var tag = (int) word & 0xFF;
            var kind = tag & 3;
            if (kind == 0) {
                final var run = (tag >>> 2) + 1;
                if (run > 60) {
                    return (long) ip << 32 | op;
                }
                // Up to 60 literal bytes in 16-byte chunks; bytes written past run are overwritten by the next element.
                LONG.set(output, op, (long) LONG.get(input, ip + 1));
                LONG.set(output, op + 8, (long) LONG.get(input, ip + 9));
                if (run > 16) {
                    var i = 16;
                    do {
                        LONG.set(output, op + i, (long) LONG.get(input, ip + 1 + i));
                        LONG.set(output, op + i + 8, (long) LONG.get(input, ip + 9 + i));
                        i += 16;
                    } while (i < run);
                }
                ip += run + 1;
                op += run;
                // A literal is almost always followed immediately by a copy; INPUT_SLACK and OUTPUT_SLACK leave room
                // for both, so fall straight into the copy loop without looping back.
                word = (long) LONG.get(input, ip);
                tag = (int) word & 0xFF;
                kind = tag & 3;
                if (kind == 0) {
                    continue;
                }
            }
            while (true) {
                // Copy #1: decoded from word (tag in byte 0, offset in bytes 1..4) without branching on kind.
                final var entry = table[tag];
                final var distance = (int) (entry >>> 48) + ((int) (word >>> 8) & (int) entry);
                final var length = (int) (entry >>> 32) & 0x7F;
                final var step = kind + (kind >>> 1) + (kind & 1);
                ip += step;
                if (distance <= 0 || distance > op - position) {
                    throw invalid(distance, op - position);
                }
                op = copy(output, op, op - distance, distance, length);
                if (op > full) {
                    return (long) ip << 32 | op;
                }
                // After a 1- or 2-byte copy (step <= 3), at least 5 bytes remain in word, enough for any next copy
                // without another memory load from input.
                if (step <= 3) {
                    word >>>= step << 3;
                    tag = (int) word & 0xFF;
                    kind = tag & 3;
                    if (kind == 0) {
                        break;
                    }
                    final var entry2 = table[tag];
                    final var distance2 = (int) (entry2 >>> 48) + ((int) (word >>> 8) & (int) entry2);
                    final var length2 = (int) (entry2 >>> 32) & 0x7F;
                    ip += kind + (kind >>> 1) + (kind & 1);
                    if (distance2 <= 0 || distance2 > op - position) {
                        throw invalid(distance2, op - position);
                    }
                    op = copy(output, op, op - distance2, distance2, length2);
                }
                if (ip > near || op > full) {
                    return (long) ip << 32 | op;
                }
                word = (long) LONG.get(input, ip);
                tag = (int) word & 0xFF;
                kind = tag & 3;
                if (kind == 0) {
                    break;
                }
            }
        }
        return (long) ip << 32 | op;
    }

    /** Copies a match of 1-64 bytes with at least {@link #OUTPUT_SLACK} bytes of room past {@code op}. */
    private static int copy(final byte[] output, final int op, final int from, final int distance,
            final int length) {
        final var stop = op + length;
        if (distance >= 16) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                LONG.set(output, op + i + 8, (long) LONG.get(output, from + i + 8));
                i += 16;
            } while (i < length);
        } else if (distance >= 8) {
            var i = 0;
            do {
                LONG.set(output, op + i, (long) LONG.get(output, from + i));
                i += 8;
            } while (i < length);
        } else {
            overlap(output, op, from, distance, length);
        }
        return stop;
    }

    /** Copies a short-distance overlapping match (distance 1-7) with at least {@link #OUTPUT_SLACK} bytes of room. */
    private static void overlap(final byte[] output, final int op, final int from, final int distance,
            final int length) {
        if (distance == 1) {
            final var word = (output[from] & 0xFFL) * 0x0101010101010101L;
            var i = 0;
            do {
                LONG.set(output, op + i, word);
                LONG.set(output, op + i + 8, word);
                i += 16;
            } while (i < length);
            return;
        }
        // Double the pattern span from from until it spans at least 16 bytes, then copy 16 bytes per iteration.
        final var stop = op + length;
        var to = op;
        while (to < stop && to - from < 16) {
            LONG.set(output, to, (long) LONG.get(output, from));
            if (to - from >= 8) {
                LONG.set(output, to + 8, (long) LONG.get(output, from + 8));
            }
            to += to - from;
        }
        for (var at = from; to < stop; to += 16, at += 16) {
            LONG.set(output, to, (long) LONG.get(output, at));
            LONG.set(output, to + 8, (long) LONG.get(output, at + 8));
        }
    }

    private static Malformed invalid(final int distance, final int offset) {
        final var reported = distance < 0 ? Integer.MAX_VALUE : distance;
        return Malformed.format("Invalid offset: " + reported + " at position " + offset);
    }
}
