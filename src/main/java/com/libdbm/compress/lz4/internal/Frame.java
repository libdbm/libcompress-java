package com.libdbm.compress.lz4.internal;

import static com.libdbm.compress.internal.Views.INT;
import static com.libdbm.compress.internal.Views.LONG;

import com.libdbm.compress.Kind;
import com.libdbm.compress.hash.XXH32;
import com.libdbm.compress.internal.ArrayCompressor;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;

/**
 * The LZ4 frame format, as the {@code lz4} tool reads and writes it: magic, header, blocks, end mark and optional
 * checksums. Skippable frames are skipped and concatenated frames decode into one output; the legacy frame is
 * {@link Kind#UNSUPPORTED}.
 */
public final class Frame {

    /** The frame magic number. */
    public static final int MAGIC = 0x184D2204;

    private static final int SKIPPABLE = 0x184D2A50;
    private static final int SKIPPABLE_MASK = 0xFFFFFFF0;
    private static final int LEGACY = 0x184C2102;

    private Frame() {
    }

    /**
     * A parsed frame header.
     *
     * @param length the header's bytes, from the magic number to the header checksum
     * @param skip for a skippable frame, the bytes that follow the header; -1 otherwise
     * @param blocks whether each block carries a checksum
     * @param content whether the frame ends with a content checksum
     * @param independent whether a match may not reach into an earlier block
     * @param block the frame's Block Maximum Size
     * @param size the declared content size, or -1 when it is not given or is 0
     */
    public record Header(int length, long skip, boolean blocks, boolean content, boolean independent, int block,
            long size) {
    }

    /**
     * The header at {@code data[offset, end)}, or null if the header is incomplete.
     *
     * @param data the input
     * @param offset the first byte of the header
     * @param end the end of the available input
     * @return the header, or null when more input is needed
     * @throws Malformed for an invalid or unsupported header
     */
    public static Header header(final byte[] data, final int offset, final int end) {
        final var available = end - offset;
        if (available < 4) {
            return null;
        }
        final var magic = (int) INT.get(data, offset);
        if ((magic & SKIPPABLE_MASK) == SKIPPABLE) {
            if (available < 8) {
                return null;
            }
            return new Header(8, Integer.toUnsignedLong((int) INT.get(data, offset + 4)), false, false, false, 0, -1);
        }
        if (magic == LEGACY) {
            throw new Malformed(Kind.UNSUPPORTED, "Legacy LZ4 frame format is not supported");
        }
        if (magic != MAGIC) {
            throw Malformed.format("Invalid LZ4 frame magic: 0x" + Integer.toHexString(magic));
        }
        if (available < 6) {
            return null;
        }
        final var flag = data[offset + 4] & 0xFF;
        if (flag >> 6 != 0x01) {
            throw Malformed.format("Unsupported LZ4 frame version " + (flag >> 6));
        }
        if ((flag & 0x02) != 0) {
            throw Malformed.format("Reserved bit set in LZ4 FLG byte");
        }
        final var descriptor = data[offset + 5] & 0xFF;
        if ((descriptor & 0x8F) != 0) {
            throw Malformed.format("Reserved bits set in LZ4 BD byte");
        }
        final var sized = (flag & 0x08) != 0;
        final var dictionary = (flag & 0x01) != 0;
        final var length = 7 + (sized ? 8 : 0) + (dictionary ? 4 : 0);
        if (available < length) {
            return null;
        }
        final var at = offset + length - 1;
        if ((data[at] & 0xFF) != check(data, offset + 4, length - 5)) {
            throw Malformed.format("Invalid LZ4 header checksum");
        }
        var position = offset + 6;
        var size = -1L;
        if (sized) {
            size = (long) LONG.get(data, position);
            // A declared size beyond 2^63 cannot fit any limit; it is treated as the largest size. A declared size of
            // 0 means unknown, as in the reference decoder.
            if (size < 0) {
                size = Long.MAX_VALUE;
            } else if (size == 0) {
                size = -1;
            }
            position += 8;
        }
        if (dictionary) {
            if ((int) INT.get(data, position) != 0) {
                throw new Malformed(Kind.UNSUPPORTED, "External dictionaries are not supported");
            }
        }
        return new Header(length, -1, (flag & 0x10) != 0, (flag & 0x04) != 0, (flag & 0x20) != 0,
                block((descriptor >> 4) & 0x07), size);
    }

    /**
     * The header checksum byte of the descriptor {@code data[offset, offset + length)}.
     *
     * @param data the header bytes
     * @param offset the first descriptor byte (the FLG byte)
     * @param length the descriptor's length
     * @return the checksum byte
     */
    public static int check(final byte[] data, final int offset, final int length) {
        return (XXH32.hash(data, offset, length, 0) >>> 8) & 0xFF;
    }

    private static int block(final int code) {
        return switch (code) {
            case 4 -> 64 * 1024;
            case 5 -> 256 * 1024;
            case 6 -> 1024 * 1024;
            case 7 -> 4 * 1024 * 1024;
            default -> throw Malformed.format("Unsupported block size code: " + code);
        };
    }

    /**
     * The Block Maximum Size code for a block of {@code size} bytes: the smallest that holds it.
     *
     * @param size the block size, 1 to 4MB
     * @return the code, 4 to 7
     */
    public static int code(final int size) {
        if (size <= 64 * 1024) {
            return 4;
        }
        if (size <= 256 * 1024) {
            return 5;
        }
        return size <= 1024 * 1024 ? 6 : 7;
    }

    /**
     * The largest frame for {@code length} input bytes in blocks of {@code block} bytes.
     *
     * @param length the input length
     * @param block the block size
     * @return the bound
     */
    public static int bound(final int length, final int block) {
        final var blocks = Math.max(1, (length + (long) block - 1) / block);
        // The header with its content size, then the end mark and the content checksum.
        final var bound = 15L + 8 + length + length / 255 + blocks * (4 + 16);
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("Input too large for one LZ4 frame array: " + length);
        }
        return (int) bound;
    }

    /**
     * The decoded size to start from: the first frame's declared content size, at least 256 bytes and at most two
     * blocks, or else four times the input, at least 1KB and at most one block. A declared size is not trusted further,
     * so a corrupt header cannot force a large allocation.
     *
     * @param input the frame
     * @return the hint
     */
    public static int hint(final byte[] input) {
        try {
            final var header = header(input, 0, input.length);
            if (header != null && header.skip() < 0) {
                if (header.size() >= 0) {
                    return (int) Math.max(256, Math.min(header.size(), header.block() * 2L));
                }
                return (int) Math.min(header.block(), Math.max(1024, input.length * 4L));
            }
        } catch (final Malformed ignored) {
            // The decoder reports it.
        }
        return (int) Math.min(Math.max(1024, input.length * 4L), Blocks.MAX);
    }

    /** Writes one frame of independent blocks, storing a block uncompressed when compression does not shrink it. */
    public static final class Writer extends ArrayCompressor {

        private final Encoder encoder;
        private final int block;
        private final boolean checksum;

        /**
         * A writer of frames with blocks of {@code block} bytes.
         *
         * @param block the block size, 1 to 4MB
         * @param checksum whether to write a content checksum
         * @param level the compression level, 1-9
         */
        public Writer(final int block, final boolean checksum, final int level) {
            this.encoder = new Encoder(level);
            this.block = block;
            this.checksum = checksum;
        }

        @Override
        protected int room(final int length) {
            return bound(length, block);
        }

        @Override
        protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position) {
            var op = position;
            INT.set(output, op, MAGIC);
            op += 4;
            // The content size lets a reader size its output once instead of guessing and growing it. As in the
            // reference encoder, an empty input has none: a declared size of 0 reads as unknown.
            final var sized = length > 0;
            final var flag = 0x40 | 0x20 | (sized ? 0x08 : 0) | (checksum ? 0x04 : 0);
            output[op] = (byte) flag;
            output[op + 1] = (byte) (code(block) << 4);
            final var descriptor = sized ? 10 : 2;
            if (sized) {
                LONG.set(output, op + 2, (long) length);
            }
            output[op + descriptor] = (byte) check(output, op, descriptor);
            op += descriptor + 1;
            var cursor = offset;
            final var end = offset + length;
            while (cursor < end) {
                final var size = Math.min(block, end - cursor);
                final var count = encoder.encode(input, cursor, size, output, op + 4);
                if (count < size) {
                    INT.set(output, op, count);
                    op += 4 + count;
                } else {
                    INT.set(output, op, size | 0x80000000);
                    System.arraycopy(input, cursor, output, op + 4, size);
                    op += 4 + size;
                }
                cursor += size;
            }
            INT.set(output, op, 0);
            op += 4;
            if (checksum) {
                INT.set(output, op, XXH32.hash(input, offset, length, 0));
                op += 4;
            }
            return op - position;
        }
    }

    /** Reads concatenated frames into one output, bounded cumulatively. */
    public static final class Reader extends BlockDecompressor {

        private final Decoder decoder = new Decoder(Long.MAX_VALUE);

        /**
         * A reader whose output never exceeds {@code limit} bytes.
         *
         * @param limit the decode limit
         */
        public Reader(final long limit) {
            super(limit);
        }

        @Override
        protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position, final int capacity) {
            if (length == 0) {
                throw Malformed.format("Empty LZ4 input");
            }
            final var end = offset + length;
            final var limit = position + capacity;
            var ip = offset;
            var op = position;
            while (ip < end) {
                final var header = header(input, ip, end);
                if (header == null) {
                    throw Malformed.format("Unexpected end of input");
                }
                ip += header.length();
                if (header.skip() >= 0) {
                    if (header.skip() > end - ip) {
                        throw Malformed.format("Unexpected end of input");
                    }
                    ip += (int) header.skip();
                    continue;
                }
                if (header.size() >= 0 && header.size() > limit() - (op - position)) {
                    throw Malformed.exceeded(limit());
                }
                final var start = op;
                while (true) {
                    final var field = u32(input, ip, end);
                    ip += 4;
                    if (field == 0) {
                        break;
                    }
                    final var size = field & 0x7FFFFFFF;
                    if (size > header.block()) {
                        throw Malformed.format("Block size " + size + " exceeds maximum " + header.block());
                    }
                    if (size > end - ip) {
                        throw Malformed.format("Unexpected end of input");
                    }
                    if (header.blocks()) {
                        if (u32(input, ip + size, end) != XXH32.hash(input, ip, size, 0)) {
                            throw Malformed.format("Block checksum mismatch");
                        }
                    }
                    if ((field & 0x80000000) != 0) {
                        if (size > limit - op) {
                            throw Malformed.limit(capacity);
                        }
                        System.arraycopy(input, ip, output, op, size);
                        op += size;
                    } else {
                        op += expand(input, ip, size, output, header.independent() ? op : start, op, limit,
                                header.block(), capacity);
                    }
                    ip += size + (header.blocks() ? 4 : 0);
                }
                if (header.content()) {
                    if (u32(input, ip, end) != XXH32.hash(output, start, op - start, 0)) {
                        throw Malformed.format("Content checksum mismatch");
                    }
                    ip += 4;
                }
                if (header.size() >= 0 && op - start != header.size()) {
                    throw Malformed.format("Decompressed size " + (op - start) + " != expected " + header.size());
                }
            }
            return op - position;
        }

        private int expand(final byte[] input, final int ip, final int size, final byte[] output, final int floor,
                final int op, final int limit, final int block, final int capacity) {
            final var room = limit - op;
            try {
                return decoder.block(input, ip, size, output, floor, op, Math.min(block, room));
            } catch (final Malformed error) {
                if (error.kind() != Kind.LIMIT) {
                    throw error;
                }
                if (block <= room) {
                    throw Malformed.format("Block decodes past the maximum block size " + block);
                }
                throw Malformed.limit(capacity);
            }
        }

        private static int u32(final byte[] input, final int ip, final int end) {
            if (end - ip < 4) {
                throw Malformed.format("Unexpected end of input");
            }
            return (int) INT.get(input, ip);
        }
    }
}
