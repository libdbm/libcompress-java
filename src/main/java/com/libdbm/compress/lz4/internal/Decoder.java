package com.libdbm.compress.lz4.internal;

import static com.libdbm.compress.internal.Views.LONG;
import static com.libdbm.compress.internal.Views.SHORT;

import java.lang.invoke.VarHandle;
import java.util.Arrays;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Malformed;
import com.libdbm.compress.internal.Matches;

/**
 * Decodes a raw LZ4 block from a {@code byte[]}, with {@link VarHandle} views for 8-byte copies.
 *
 * <p>The block may end after a literal run or after a match. The LZ4 end-of-block rules (the last sequence is literals
 * only, the last five bytes are literals, and the last match starts at least 12 bytes before the end) are not
 * enforced: a block that breaks them still decodes to the bytes it describes.
 */
public final class Decoder extends BlockDecompressor {

    private static final int MIN_MATCH = 4;
    // Input slack for the fast loop: 1 token byte, up to 14 literals (read as a 16-byte wild load), and a 2-byte
    // offset (1 + 16 = 17 and 1 + 14 + 2 = 17, so 18 bytes always covers both).
    private static final int INPUT_SLACK = 18;
    // Output slack for the fast loop: up to 14 literals (written as 16 bytes) plus a fast match of up to 32 bytes
    // (14 + 32 = 46 <= 48), so after any fast-path literal copy at least 34 bytes remain before limit.
    private static final int OUTPUT_SLACK = 48;

    /**
     * A decoder whose output never exceeds {@code limit} bytes.
     *
     * @param limit the decode limit
     */
    public Decoder(final long limit) {
        super(limit);
    }

    @Override
    protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position, final int capacity) {
        return block(input, offset, length, output, position, position, capacity);
    }

    /**
     * Decodes one block into {@code output} from {@code position}, writing at most {@code capacity} bytes. Matches
     * may reach back to {@code floor}: the block's own start for an independent block, the frame's start for a linked
     * one.
     *
     * @param input the compressed array
     * @param offset the first byte of the block
     * @param length the block's length
     * @param output the destination array
     * @param floor the earliest output index a match may copy from
     * @param position the index of the first byte written
     * @param capacity the most bytes that may be written
     * @return the number of bytes written
     */
    int block(final byte[] input, final int offset, final int length, final byte[] output, final int floor,
            final int position, final int capacity) {
        if (length == 0) {
            throw Malformed.format("Empty LZ4 block");
        }
        final var end = offset + length;
        final var limit = position + capacity;
        final var safe = end - INPUT_SLACK;
        final var room = limit - OUTPUT_SLACK;
        // The bounds for an unrolled 32-byte copy of extended literals.
        final var spare = end - 34;
        final var space = room - 32;
        var ip = offset;
        var op = position;
        while (ip <= safe && op <= room) {
            final var token = input[ip++] & 0xFF;
            var literals = token >>> 4;
            if (literals != 15) {
                LONG.set(output, op, (long) LONG.get(input, ip));
                LONG.set(output, op + 8, (long) LONG.get(input, ip + 8));
                ip += literals;
                op += literals;
            } else {
                var value = input[ip++] & 0xFF;
                if (value <= 17 && ip <= spare && op <= space) {
                    // Common extended literals (15..32 bytes): copy 32 bytes unrolled with enough slack remaining
                    // for the 2-byte offset (32 + 2 = 34) and a fast match (op + 32 <= room).
                    literals = 15 + value;
                    LONG.set(output, op, (long) LONG.get(input, ip));
                    LONG.set(output, op + 8, (long) LONG.get(input, ip + 8));
                    LONG.set(output, op + 16, (long) LONG.get(input, ip + 16));
                    LONG.set(output, op + 24, (long) LONG.get(input, ip + 24));
                    ip += literals;
                    op += literals;
                } else {
                    long total = 15 + value;
                    while (value == 255) {
                        if (ip >= end) {
                            throw Malformed.format("Unexpected end while reading literal length extension");
                        }
                        value = input[ip++] & 0xFF;
                        total += value;
                    }
                    if (total > end - ip) {
                        throw Malformed.format("Literal length exceeds block size");
                    }
                    if (total > limit - op) {
                        throw Malformed.limit(capacity);
                    }
                    literals = (int) total;
                    System.arraycopy(input, ip, output, op, literals);
                    ip += literals;
                    op += literals;
                    if (ip >= end) {
                        return op - position;
                    }
                    if (ip + 1 >= end) {
                        throw Malformed.format("Truncated offset in block");
                    }
                    if (op > room) {
                        return tail(input, ip, end, output, floor, op, position, limit, capacity, token & 0x0F);
                    }
                }
            }
            final var distance = (short) SHORT.get(input, ip) & 0xFFFF;
            ip += 2;
            final var quick = token & 0x0F;
            final var from = op - distance;
            if (quick <= 12 && distance >= 8 && from >= floor) {
                LONG.set(output, op, (long) LONG.get(output, from));
                LONG.set(output, op + 8, (long) LONG.get(output, from + 8));
                op += quick + MIN_MATCH;
                continue;
            }
            if (distance == 0 || from < floor) {
                throw invalid(distance, op - floor);
            }
            final int match;
            if (quick != 15) {
                match = quick + MIN_MATCH;
            } else {
                if (ip >= end) {
                    throw Malformed.format("Unexpected end while reading match length extension");
                }
                var value = input[ip++] & 0xFF;
                if (value < 255) {
                    match = 19 + value;
                } else {
                    var size = 19L + 255;
                    do {
                        if (ip >= end) {
                            throw Malformed.format("Unexpected end while reading match length extension");
                        }
                        value = input[ip++] & 0xFF;
                        size += value;
                    } while (value == 255);
                    if (size > limit - op) {
                        throw Malformed.limit(capacity);
                    }
                    op = copy(output, op, distance, (int) size, limit);
                    continue;
                }
            }
            if (match <= 32 && distance >= 16) {
                // At least 34 bytes remain before limit here (op <= limit - 34), so a 32-byte wild copy is in bounds.
                LONG.set(output, op, (long) LONG.get(output, from));
                LONG.set(output, op + 8, (long) LONG.get(output, from + 8));
                LONG.set(output, op + 16, (long) LONG.get(output, from + 16));
                LONG.set(output, op + 24, (long) LONG.get(output, from + 24));
                op += match;
                continue;
            }
            if (match > limit - op) {
                throw Malformed.limit(capacity);
            }
            op = copy(output, op, distance, match, limit);
        }
        return tail(input, ip, end, output, floor, op, position, limit, capacity);
    }

    private static Malformed invalid(final int distance, final int written) {
        if (distance == 0) {
            return Malformed.format("Invalid match offset: 0 (offset must be at least 1)");
        }
        return Malformed.format("Invalid match offset: " + distance + " exceeds output length " + written);
    }

    private static int tail(final byte[] input, final int start, final int end, final byte[] output,
            final int floor, final int out, final int position, final int limit, final int capacity, final int quick) {
        var ip = start;
        var op = out;
        final var distance = (short) SHORT.get(input, ip) & 0xFFFF;
        ip += 2;
        if (distance == 0 || distance > op - floor) {
            throw invalid(distance, op - floor);
        }
        long size = quick;
        if (size == 15) {
            int value;
            do {
                if (ip >= end) {
                    throw Malformed.format("Unexpected end while reading match length extension");
                }
                value = input[ip++] & 0xFF;
                size += value;
            } while (value == 255);
        }
        size += MIN_MATCH;
        if (size > limit - op) {
            throw Malformed.limit(capacity);
        }
        op = copy(output, op, distance, (int) size, limit);
        return tail(input, ip, end, output, floor, op, position, limit, capacity);
    }

    private static int tail(final byte[] input, final int start, final int end, final byte[] output, final int floor,
            final int out, final int position, final int limit, final int capacity) {
        var ip = start;
        var op = out;
        while (ip < end) {
            final var token = input[ip++] & 0xFF;
            var literals = token >>> 4;
            if (literals == 15) {
                long total = literals;
                int value;
                do {
                    if (ip >= end) {
                        throw Malformed.format("Unexpected end while reading literal length extension");
                    }
                    value = input[ip++] & 0xFF;
                    total += value;
                } while (value == 255);
                if (total > end - ip) {
                    throw Malformed.format("Literal length exceeds block size");
                }
                literals = (int) total;
            }
            if (literals > 0) {
                if (literals > end - ip) {
                    throw Malformed.format("Literal length exceeds block size");
                }
                if (literals > limit - op) {
                    throw Malformed.limit(capacity);
                }
                System.arraycopy(input, ip, output, op, literals);
                ip += literals;
                op += literals;
            }
            if (ip >= end) {
                break;
            }
            if (ip + 1 >= end) {
                throw Malformed.format("Truncated offset in block");
            }
            final var distance = (short) SHORT.get(input, ip) & 0xFFFF;
            ip += 2;
            if (distance == 0 || distance > op - floor) {
                throw invalid(distance, op - floor);
            }
            long size = token & 0x0F;
            if (size == 15) {
                int value;
                do {
                    if (ip >= end) {
                        throw Malformed.format("Unexpected end while reading match length extension");
                    }
                    value = input[ip++] & 0xFF;
                    size += value;
                } while (value == 255);
            }
            size += MIN_MATCH;
            if (size > limit - op) {
                throw Malformed.limit(capacity);
            }
            op = copy(output, op, distance, (int) size, limit);
        }
        return op - position;
    }

    /**
     * The match copy for LZ4, whose matches are mostly short: kept apart from {@link Matches#copy}, which measured
     * slower on LZ4 inputs with many short overlapping matches.
     */
    private static int copy(final byte[] output, final int start, final int distance, final int match,
            final int limit) {
        var op = start;
        final var stop = op + match;
        var from = op - distance;
        if (distance >= 16 && stop <= limit - 16) {
            if (distance >= match && match >= 64) {
                System.arraycopy(output, from, output, op, match);
                return stop;
            }
            do {
                LONG.set(output, op, (long) LONG.get(output, from));
                LONG.set(output, op + 8, (long) LONG.get(output, from + 8));
                op += 16;
                from += 16;
            } while (op < stop);
            return stop;
        }
        if (distance >= 8 && stop <= limit - 8) {
            do {
                LONG.set(output, op, (long) LONG.get(output, from));
                op += 8;
                from += 8;
            } while (op < stop);
            return stop;
        }
        if (distance == 1) {
            Arrays.fill(output, op, stop, output[from]);
            return stop;
        }
        if (distance >= match) {
            System.arraycopy(output, from, output, op, match);
            return stop;
        }
        if (match >= 256) {
            // A long run of a short pattern: the shared copy's doubling array copies are faster.
            return Matches.copy(output, op, distance, match, limit);
        }
        // Overlapping match (distance >= 2, distance < match): double the pattern span until it reaches at least
        // 16 bytes (at most 21 bytes written), then copy 16 bytes at a time without ever writing past stop.
        var i = op;
        if (match >= 32) {
            var span = distance;
            while (span < 16) {
                for (var j = 0; j < span; j++) {
                    output[i + j] = output[i - span + j];
                }
                i += span;
                span <<= 1;
            }
            for (; i <= stop - 16; i += 16) {
                LONG.set(output, i, (long) LONG.get(output, i - span));
                LONG.set(output, i + 8, (long) LONG.get(output, i - span + 8));
            }
        }
        for (; i < stop; i++) {
            output[i] = output[i - distance];
        }
        return stop;
    }
}
