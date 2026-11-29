package com.libdbm.compress.snappy.internal;

import static com.libdbm.compress.internal.Views.INT;
import static com.libdbm.compress.internal.Views.LONG;

import java.util.Arrays;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;
import com.libdbm.compress.internal.Varint;

/**
 * The Snappy raw block decoder: it reads the declared length, rejects one the body cannot produce, and decodes exactly
 * that many bytes. It reads 1-, 2- and 4-byte copy offsets.
 */
public final class Decoder extends BlockDecompressor {

    /** Input the fast loop keeps before the end: a tag and a literal of up to 60 bytes read as eight words. */
    private static final int INPUT_SLACK = 65;

    /**
     * Output the fast loop keeps before the end: a copy of up to 64 bytes written as words writes at most 7 bytes
     * past it; doubling a short pattern first writes less.
     */
    private static final int OUTPUT_SLACK = 71;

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
            throw Malformed.format("cannot decompress empty input");
        }
        final long packed;
        try {
            packed = Varint.read(input, offset, end, 5);
        } catch (final Malformed error) {
            throw Malformed.format("invalid Snappy length prefix: " + error.getMessage());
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
            throw Malformed.format("declared length " + declared + " exceeds the maximum expansion (" + expansion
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
                            throw Malformed.format("truncated literal length at offset " + ip);
                        }
                        literal = 0;
                        for (var i = 0; i < bytes; i++) {
                            literal |= (input[ip + i] & 0xFF) << (8 * i);
                        }
                        ip += bytes;
                    }
                    final var count = Integer.toUnsignedLong(literal) + 1;
                    if (count > end - ip) {
                        throw Malformed.format("literal extends past end of input");
                    }
                    if (count > limit - op) {
                        throw Malformed.format("literal write exceeds output buffer");
                    }
                    final var run = (int) count;
                    if (run <= 64 && limit - op - run >= 8 && end - ip - run >= 8) {
                        var i = 0;
                        do {
                            LONG.set(output, op + i, (long) LONG.get(input, ip + i));
                            i += 8;
                        } while (i < run);
                    } else {
                        System.arraycopy(input, ip, output, op, run);
                    }
                    ip += run;
                    op += run;
                    continue;
                }
                case 1 -> {
                    if (ip + 2 > end) {
                        throw Malformed.format("truncated copy tag at offset " + ip);
                    }
                    length = 4 + ((tag >> 2) & 7);
                    distance = ((tag & 0xE0) << 3) | (input[ip + 1] & 0xFF);
                    ip += 2;
                }
                case 2 -> {
                    if (ip + 3 > end) {
                        throw Malformed.format("truncated copy tag at offset " + ip);
                    }
                    length = (tag >> 2) + 1;
                    distance = (input[ip + 1] & 0xFF) | (input[ip + 2] & 0xFF) << 8;
                    ip += 3;
                }
                default -> {
                    if (ip + 5 > end) {
                        throw Malformed.format("truncated copy tag at offset " + ip);
                    }
                    length = (tag >> 2) + 1;
                    final var wide = Integer.toUnsignedLong((int) INT.get(input, ip + 1));
                    distance = wide > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) wide;
                    ip += 5;
                }
            }
            if (distance == 0 || distance > op - position) {
                throw Malformed.format("invalid offset: " + distance + " at position " + (op - position));
            }
            if (length > limit - op) {
                throw Malformed.format("copy write exceeds output buffer");
            }
            final var from = op - distance;
            if (distance >= 8 && limit - op - length >= 8) {
                var i = 0;
                do {
                    LONG.set(output, op + i, (long) LONG.get(output, from + i));
                    i += 8;
                } while (i < length);
            } else if (distance >= length) {
                System.arraycopy(output, from, output, op, length);
            } else if (distance == 1) {
                Arrays.fill(output, op, op + length, output[from]);
            } else if (limit - op - length >= 8) {
                // A short distance: the first 8 bytes one at a time, then 8 at a time from the nearest multiple of
                // the distance at least 8 back, which holds the same bytes and is already written.
                for (var i = 0; i < 8; i++) {
                    output[op + i] = output[from + i];
                }
                final var step = distance * ((8 + distance - 1) / distance);
                for (var i = 8; i < length; i += 8) {
                    LONG.set(output, op + i, (long) LONG.get(output, op + i - step));
                }
            } else {
                for (var i = 0; i < length; i++) {
                    output[op + i] = output[from + i];
                }
            }
            op += length;
        }
        if (op != limit) {
            throw Malformed.format("decompressed size mismatch: expected " + size + ", got " + (op - position));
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
        var ip = start;
        var op = first;
        while (ip <= near && op <= full) {
            final var tag = input[ip] & 0xFF;
            final int length;
            final int distance;
            switch (tag & 3) {
                case 0 -> {
                    final var run = (tag >>> 2) + 1;
                    if (run > 60) {
                        return (long) ip << 32 | op;
                    }
                    // 8 bytes at a time; bytes written past the literal are overwritten later.
                    var i = 0;
                    do {
                        LONG.set(output, op + i, (long) LONG.get(input, ip + 1 + i));
                        i += 8;
                    } while (i < run);
                    ip += run + 1;
                    op += run;
                    continue;
                }
                case 1 -> {
                    length = 4 + ((tag >> 2) & 7);
                    distance = ((tag & 0xE0) << 3) | (input[ip + 1] & 0xFF);
                    ip += 2;
                }
                case 2 -> {
                    length = (tag >> 2) + 1;
                    distance = (input[ip + 1] & 0xFF) | (input[ip + 2] & 0xFF) << 8;
                    ip += 3;
                }
                default -> {
                    length = (tag >> 2) + 1;
                    final var wide = Integer.toUnsignedLong((int) INT.get(input, ip + 1));
                    distance = wide > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) wide;
                    ip += 5;
                }
            }
            if (distance == 0 || distance > op - position) {
                throw Malformed.format("invalid offset: " + distance + " at position " + (op - position));
            }
            final var from = op - distance;
            final var stop = op + length;
            if (distance >= 8) {
                // Each word read was written before, and bytes written past the copy are overwritten later.
                var i = 0;
                do {
                    LONG.set(output, op + i, (long) LONG.get(output, from + i));
                    i += 8;
                } while (i < length);
            } else if (distance == 1) {
                // A run of one byte: that byte in every lane of a word, written a word at a time.
                final var word = (output[from] & 0xFFL) * 0x0101010101010101L;
                var i = 0;
                do {
                    LONG.set(output, op + i, word);
                    i += 8;
                } while (i < length);
            } else {
                // A pattern shorter than a word is doubled by word copies from the match start until it spans one:
                // each copy leaves a whole number of periods valid. Then words are copied at that distance, a multiple
                // of the period.
                var to = op;
                while (to - from < 8) {
                    LONG.set(output, to, (long) LONG.get(output, from));
                    to += to - from;
                }
                for (var at = from; to < stop; to += 8, at += 8) {
                    LONG.set(output, to, (long) LONG.get(output, at));
                }
            }
            op = stop;
        }
        return (long) ip << 32 | op;
    }
}
