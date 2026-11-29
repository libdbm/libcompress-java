package org.libdbm.compress.zstd.internal;

import static org.libdbm.compress.internal.Views.INT;

import java.util.Arrays;
import org.libdbm.compress.Kind;
import org.libdbm.compress.internal.BlockDecompressor;
import org.libdbm.compress.internal.Blocks;
import org.libdbm.compress.internal.Malformed;
import org.libdbm.compress.internal.XXH64;

/**
 * Zstd frames (RFC 8878 section 3.1): the frame header, raw, RLE and compressed blocks, and the optional content
 * checksum. Skippable frames are skipped and concatenated frames decode into one output; a frame with a dictionary is
 * {@link Kind#UNSUPPORTED}.
 */
public final class Frame {

    /** The frame magic number. */
    public static final int MAGIC = 0xFD2FB528;

    /** The largest block, compressed or regenerated. */
    public static final int MAX_BLOCK = 128 * 1024;

    private static final int SKIPPABLE = 0x184D2A50;
    private static final int SKIPPABLE_MASK = 0xFFFFFFF0;

    private Frame() {
    }

    /**
     * A parsed frame header.
     *
     * @param length the header's bytes, from the magic number to the end of the content size
     * @param skip for a skippable frame, the bytes that follow the header; -1 otherwise
     * @param checksum whether the frame ends with a content checksum
     * @param window the declared window size, or -1 for a single-segment frame
     * @param size the declared content size, or -1
     */
    public record Header(int length, long skip, boolean checksum, long window, long size) {

        /**
         * The largest block this frame may hold: the smaller of its window (or content size) and 128KB.
         *
         * @return the block limit
         */
        public int block() {
            final var bound = window >= 0 ? window : size;
            return bound >= 0 && bound < MAX_BLOCK ? (int) bound : MAX_BLOCK;
        }
    }

    /**
     * The frame header at {@code data[offset, end)}, or null if it is incomplete.
     *
     * @param data the input
     * @param offset the first header byte
     * @param end the end of the available input
     * @return the header, or null when more input is needed
     * @throws Malformed for an invalid or unsupported header
     */
    public static Header header(final byte[] data, final int offset, final int end) {
        final var available = end - offset;
        if (available < 4) {
            return null;
        }
        final var magic = u32(data, offset);
        if ((magic & SKIPPABLE_MASK) == SKIPPABLE) {
            if (available < 8) {
                return null;
            }
            return new Header(8, Integer.toUnsignedLong(u32(data, offset + 4)), false, -1, -1);
        }
        if (magic != MAGIC) {
            throw Malformed.format("invalid Zstd magic number: 0x" + Integer.toHexString(magic));
        }
        if (available < 5) {
            return null;
        }
        final var descriptor = data[offset + 4] & 0xFF;
        if ((descriptor & 0x08) != 0) {
            throw Malformed.format("frame header descriptor reserved bit is set");
        }
        final var single = (descriptor & 0x20) != 0;
        final var checksum = (descriptor & 0x04) != 0;
        final var dictionary = descriptor & 0x03;
        final var flag = (descriptor >> 6) & 0x03;
        final var dictionaryBytes = dictionary > 0 ? 1 << (dictionary - 1) : 0;
        // 1, 2, 4 or 8 bytes by flag; flag 0 without a single segment means no size field.
        final var sizeBytes = flag == 0 && !single ? 0 : 1 << flag;
        final var length = 5 + (single ? 0 : 1) + dictionaryBytes + sizeBytes;
        if (available < length) {
            return null;
        }
        var position = offset + 5;
        var window = -1L;
        if (!single) {
            final var value = data[position++] & 0xFF;
            final var base = 1L << (10 + (value >> 3));
            window = base + (base / 8) * (value & 0x07);
        }
        if (dictionaryBytes > 0) {
            final var id = little(data, position, dictionaryBytes);
            position += dictionaryBytes;
            if (id != 0) {
                throw new Malformed(Kind.UNSUPPORTED,
                        "dictionary compression (id=" + Long.toUnsignedString(id) + ") is not supported");
            }
        }
        var size = -1L;
        if (sizeBytes > 0) {
            size = little(data, position, sizeBytes);
            if (flag == 1) {
                size += 256;
            }
            // A declared size beyond 2^63 cannot fit any limit; it is treated as the largest size.
            if (size < 0) {
                size = Long.MAX_VALUE;
            }
        }
        return new Header(length, -1, checksum, window, size);
    }

    /**
     * The decoded size to start from: the first frame's declared content size, or 64KB when it declares none, capped
     * at the larger of ten times the input and 64KB (and at 1GB), and at least 1KB.
     *
     * @param input the frames
     * @return the hint
     */
    public static int hint(final byte[] input) {
        var size = 64 * 1024L;
        try {
            final var header = header(input, 0, input.length);
            if (header != null && header.skip() < 0 && header.size() >= 0) {
                size = header.size();
            }
        } catch (final Malformed ignored) {
            // The decoder reports it.
        }
        final var most = Math.min(Math.max(input.length * 10L, 64 * 1024), 1L << 30);
        return (int) Math.min(Math.max(Math.min(size, most), 1024), Blocks.MAX);
    }

    static int u32(final byte[] data, final int at) {
        return (int) INT.get(data, at);
    }

    private static long little(final byte[] data, final int at, final int count) {
        var value = 0L;
        for (var i = 0; i < count; i++) {
            value |= (long) (data[at + i] & 0xFF) << (8 * i);
        }
        return value;
    }

    /** Reads concatenated frames into one output, bounded cumulatively. */
    public static final class Reader extends BlockDecompressor {

        private final Literals literals = new Literals();
        private final Sequences sequences = new Sequences();
        private final long widest;

        /**
         * A reader whose output never exceeds {@code limit} bytes and whose frame window never exceeds
         * {@code widest} bytes.
         *
         * @param limit the decode limit
         * @param widest the largest accepted frame window size
         */
        public Reader(final long limit, final long widest) {
            super(limit);
            this.widest = widest;
        }

        @Override
        protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position, final int capacity) {
            if (length == 0) {
                throw Malformed.format("input too short for Zstd frame");
            }
            final var end = offset + length;
            final var limit = position + capacity;
            var ip = offset;
            var op = position;
            while (ip < end) {
                final var header = header(input, ip, end);
                if (header == null) {
                    throw Malformed.format("incomplete frame header");
                }
                ip += header.length();
                if (header.skip() >= 0) {
                    if (header.skip() > end - ip) {
                        throw Malformed.format("skippable frame exceeds input bounds");
                    }
                    ip += (int) header.skip();
                    continue;
                }
                if (header.size() >= 0 && header.size() > limit() - (op - position)) {
                    throw Malformed.exceeded(limit());
                }
                final var window = header.window() >= 0 ? header.window() : header.size();
                if (window > widest) {
                    throw Malformed.window(window, widest);
                }
                final var start = op;
                final var block = header.block();
                literals.reset();
                sequences.reset();
                var last = false;
                while (!last) {
                    if (end - ip < 3) {
                        throw Malformed.format("unexpected end of frame while reading block header");
                    }
                    final var field = (input[ip] & 0xFF) | (input[ip + 1] & 0xFF) << 8 | (input[ip + 2] & 0xFF) << 16;
                    ip += 3;
                    last = (field & 1) != 0;
                    final var size = field >>> 3;
                    if (size > block) {
                        throw Malformed.format("block size " + size + " exceeds maximum " + block + " bytes");
                    }
                    switch ((field >> 1) & 3) {
                        case 0 -> {
                            if (size > limit - op) {
                                throw Malformed.limit(capacity);
                            }
                            if (size > end - ip) {
                                throw Malformed.format("raw block extends beyond input");
                            }
                            System.arraycopy(input, ip, output, op, size);
                            ip += size;
                            op += size;
                        }
                        case 1 -> {
                            if (size > limit - op) {
                                throw Malformed.limit(capacity);
                            }
                            if (ip >= end) {
                                throw Malformed.format("RLE block missing byte value");
                            }
                            Arrays.fill(output, op, op + size, input[ip]);
                            ip++;
                            op += size;
                        }
                        case 2 -> {
                            if (size > end - ip) {
                                throw Malformed.format("compressed block extends beyond input data");
                            }
                            final var stop = (int) Math.min((long) op + block, Integer.MAX_VALUE);
                            try {
                                final var after = literals.decode(input, ip, ip + size);
                                op = sequences.execute(input, after, ip + size, literals, output, start, op, stop,
                                        limit, window);
                            } catch (final Malformed error) {
                                throw error.kind() == Kind.LIMIT ? Malformed.limit(capacity) : error;
                            }
                            ip += size;
                        }
                        default -> throw Malformed.format("reserved block type encountered");
                    }
                }
                if (header.checksum()) {
                    if (end - ip < 4) {
                        throw Malformed.format("missing content checksum");
                    }
                    final var expected = u32(input, ip);
                    ip += 4;
                    final var actual = (int) XXH64.hash(output, start, op - start, 0);
                    if (actual != expected) {
                        throw Malformed.format("content checksum mismatch: expected=0x" + Integer.toHexString(expected)
                                + ", actual=0x" + Integer.toHexString(actual));
                    }
                }
                if (header.size() >= 0 && op - start != header.size()) {
                    throw Malformed.format("content size mismatch: expected " + header.size() + ", got "
                            + (op - start));
                }
            }
            return op - position;
        }
    }
}
