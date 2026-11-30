package com.libdbm.compress.lz4.internal;

import static com.libdbm.compress.internal.Views.LONG;
import static com.libdbm.compress.internal.Views.SHORT;

import java.lang.invoke.VarHandle;
import java.util.Arrays;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Malformed;

/**
 * Decodes a raw LZ4 block from a {@code byte[]}, with {@link VarHandle} views for 8-byte copies.
 *
 * <p>The block may end after a literal run or after a match. The LZ4 end-of-block rules (the last sequence is literals
 * only, the last five bytes are literals, and the last match starts at least 12 bytes before the end) are not
 * enforced: a block that breaks them still decodes to the bytes it describes.
 */
public final class Decoder extends BlockDecompressor {

    private static final int MIN_MATCH = 4;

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
        var ip = offset;
        var op = position;
        while (ip < end) {
            final var token = input[ip++] & 0xFF;
            var literals = token >>> 4;
            final int distance;
            if (literals != 15 && end - ip >= 16 && limit - op >= 40) {
                // Fast path: at most 14 literals, copied as 16 bytes, and an offset that is known to follow them
                // because the input continues past ip + 16.
                LONG.set(output, op, (long) LONG.get(input, ip));
                LONG.set(output, op + 8, (long) LONG.get(input, ip + 8));
                ip += literals;
                op += literals;
                distance = (short) SHORT.get(input, ip) & 0xFFFF;
                ip += 2;
                final var quick = token & 0x0F;
                if (quick != 15 && distance >= 8 && distance <= op - floor) {
                    // At most 18 match bytes, copied as 24, eight bytes apart so overlap is resolved in order.
                    final var from = op - distance;
                    LONG.set(output, op, (long) LONG.get(output, from));
                    LONG.set(output, op + 8, (long) LONG.get(output, from + 8));
                    LONG.set(output, op + 16, (long) LONG.get(output, from + 16));
                    op += quick + MIN_MATCH;
                    continue;
                }
            } else {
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
                    if (literals <= end - ip - 8 && literals <= limit - op - 8) {
                        var i = 0;
                        do {
                            LONG.set(output, op + i, (long) LONG.get(input, ip + i));
                            i += 8;
                        } while (i < literals);
                    } else {
                        System.arraycopy(input, ip, output, op, literals);
                    }
                    ip += literals;
                    op += literals;
                }
                if (ip >= end) {
                    break;
                }
                if (ip + 1 >= end) {
                    throw Malformed.format("Truncated offset in block");
                }
                distance = (short) SHORT.get(input, ip) & 0xFFFF;
                ip += 2;
            }
            if (distance == 0) {
                throw Malformed.format("Invalid match offset: 0 (offset must be at least 1)");
            }
            if (distance > op - floor) {
                throw Malformed.format("Invalid match offset: " + distance + " exceeds output length " + (op - floor));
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
            final var match = (int) size;
            final var stop = op + match;
            var from = op - distance;
            if (stop <= limit - 8) {
                if (distance >= 8) {
                    do {
                        LONG.set(output, op, (long) LONG.get(output, from));
                        op += 8;
                        from += 8;
                    } while (op < stop);
                } else if (distance == 1) {
                    Arrays.fill(output, op, stop, output[from]);
                } else {
                    // The first eight bytes one at a time; then the pattern repeats with period distance, so read
                    // from the smallest multiple of distance that is at least 8 back, with 8-byte copies.
                    for (var i = 0; i < 8; i++) {
                        output[op + i] = output[from + i];
                    }
                    op += 8;
                    from = op - (8 + distance - 1) / distance * distance;
                    while (op < stop) {
                        LONG.set(output, op, (long) LONG.get(output, from));
                        op += 8;
                        from += 8;
                    }
                }
            } else if (distance == 1) {
                Arrays.fill(output, op, stop, output[from]);
            } else if (distance >= match) {
                System.arraycopy(output, from, output, op, match);
            } else {
                for (var i = op; i < stop; i++) {
                    output[i] = output[from++];
                }
            }
            op = stop;
        }
        return op - position;
    }
}
