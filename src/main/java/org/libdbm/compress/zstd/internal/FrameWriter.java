package org.libdbm.compress.zstd.internal;

import java.util.Arrays;
import org.libdbm.compress.internal.ArrayCompressor;
import org.libdbm.compress.internal.Blocks;
import org.libdbm.compress.internal.XXH64;

/**
 * The Zstd frame encoder: a frame of blocks of at most {@code block} bytes, each written RLE when it is one repeated
 * byte, compressed when that is smaller, raw otherwise. Content up to 8MB is a single segment; larger content declares
 * an 8MB window. Matches and repeat offsets reach across the blocks of the frame.
 */
public final class FrameWriter extends ArrayCompressor {

    /** Content larger than this is written with a window descriptor rather than as a single segment. */
    static final int WINDOW_LIMIT = 8 << 20;

    /** The window descriptor of an 8MB window. */
    static final int WINDOW_DESCRIPTOR = 13 << 3;

    private final int block;
    private final boolean checksum;
    private final BlockWriter writer;

    /**
     * An encoder at {@code level}.
     *
     * @param level the compression level, 1-22
     * @param block the most input per block, 1 to 128KB
     * @param checksum whether to write the content checksum
     * @param validate whether each compressed block is decoded and compared before it is used
     * @param strict whether an encoding failure throws instead of falling back to a raw block
     */
    public FrameWriter(final int level, final int block, final boolean checksum, final boolean validate,
            final boolean strict) {
        this.block = block;
        this.checksum = checksum;
        this.writer = new BlockWriter(depth(level), level >= 6 ? 3 : 4, nice(level), strength(level), level <= 3,
                chain(level), validate, strict);
    }

    /**
     * The hash chain search depth of {@code level}: the most candidates tried at each position.
     *
     * @param level the compression level
     * @return the depth
     */
    static int depth(final int level) {
        if (level <= 1) {
            return 4;
        }
        if (level <= 2) {
            return 8;
        }
        if (level <= 3) {
            return 32;
        }
        if (level <= 4) {
            return 48;
        }
        if (level <= 5) {
            return 64;
        }
        if (level <= 6) {
            return 96;
        }
        if (level <= 9) {
            return 128;
        }
        if (level <= 12) {
            return 256;
        }
        return level <= 16 ? 512 : 1024;
    }

    /**
     * The hash chain size of {@code level}, as bits: how far back a chain leads, from 64KB at levels 1-3 to 4MB from
     * level 16. Compared with 64KB chains at every level, the longer chains give 3-7% smaller output at levels 4-22,
     * for 1.3x the time at levels 4-9 and up to 5.6x from level 17.
     *
     * @param level the compression level
     * @return the chain bits
     */
    static int chain(final int level) {
        if (level <= 3) {
            return 16;
        }
        if (level <= 9) {
            return 18;
        }
        return level <= 15 ? 20 : 22;
    }

    /**
     * How fast the search skips ahead after misses at {@code level}: fastest at levels 1 and 2, not at all from
     * level 6.
     *
     * @param level the compression level
     * @return the skip strength
     */
    static int strength(final int level) {
        if (level <= 1) {
            return 5;
        }
        if (level <= 2) {
            return 6;
        }
        return level <= 5 ? 8 : 31;
    }

    /**
     * The match length that ends a search at {@code level}: longer at higher levels, unlimited from level 17.
     *
     * @param level the compression level
     * @return the length
     */
    static int nice(final int level) {
        if (level <= 2) {
            return 16;
        }
        if (level <= 5) {
            return 32;
        }
        if (level <= 9) {
            return 64;
        }
        return level <= 16 ? 128 : Integer.MAX_VALUE;
    }

    /**
     * The largest frame for {@code length} input bytes: {@code 32 + length + 4 * (length / block + 1)}, the input
     * stored raw plus room for the frame header, the block headers and the checksum.
     *
     * @param length the input length
     * @param block the block size
     * @return the bound
     */
    public static int bound(final int length, final int block) {
        final var bound = 32L + length + (length / block + 1) * 4L;
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("input too large for one Zstd frame array: " + length);
        }
        return (int) bound;
    }

    @Override
    protected int room(final int length) {
        return bound(length, block);
    }

    @Override
    protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position) {
        var op = position;
        op = u32(output, op, Frame.MAGIC);
        op = header(output, op, length, checksum);
        if (length == 0) {
            op = header(output, op, true, 0, 0);
        } else {
            writer.frame(input, offset, length);
            var at = 0;
            while (at < length) {
                final var size = Math.min(block, length - at);
                final var last = at + size >= length;
                if (repeated(input, offset + at, size)) {
                    op = header(output, op, last, 1, size);
                    output[op++] = input[offset + at];
                } else {
                    final var compressed = writer.encode(input, offset, at, at + size);
                    if (compressed > 0 && compressed < size) {
                        op = header(output, op, last, 2, compressed);
                        System.arraycopy(writer.bytes(), 0, output, op, compressed);
                        op += compressed;
                    } else {
                        writer.discard();
                        op = header(output, op, last, 0, size);
                        System.arraycopy(input, offset + at, output, op, size);
                        op += size;
                    }
                }
                at += size;
            }
        }
        if (checksum) {
            op = u32(output, op, (int) XXH64.hash(input, offset, length, 0));
        }
        return op - position;
    }

    /**
     * Writes the frame header after the magic number: the descriptor, an 8MB window descriptor for content over 8MB,
     * and the content size in the fewest bytes.
     *
     * @param output the destination
     * @param position the first byte written
     * @param size the content size, which is always written
     * @param checksum whether the frame has a content checksum
     * @return the position after the header
     */
    static int header(final byte[] output, final int position, final long size, final boolean checksum) {
        var op = position;
        final int flag;
        if (size < 256) {
            flag = 0;
        } else if (size <= 65791) {
            flag = 1;
        } else if (size < 4294967296L) {
            flag = 2;
        } else {
            flag = 3;
        }
        final var single = size <= WINDOW_LIMIT;
        output[op++] = (byte) (flag << 6 | (single ? 0x20 : 0) | (checksum ? 0x04 : 0));
        if (!single) {
            output[op++] = (byte) WINDOW_DESCRIPTOR;
        }
        final var value = flag == 1 ? size - 256 : size;
        final var bytes = 1 << flag;
        for (var i = 0; i < bytes; i++) {
            output[op++] = (byte) (value >>> (8 * i));
        }
        return op;
    }

    /**
     * Writes a block header.
     *
     * @param output the destination
     * @param position the first byte written
     * @param last whether this is the frame's last block
     * @param type 0 raw, 1 RLE, 2 compressed
     * @param size the block size field
     * @return the position after the header
     */
    static int header(final byte[] output, final int position, final boolean last, final int type, final int size) {
        final var field = (last ? 1 : 0) | type << 1 | size << 3;
        output[position] = (byte) field;
        output[position + 1] = (byte) (field >>> 8);
        output[position + 2] = (byte) (field >>> 16);
        return position + 3;
    }

    private static int u32(final byte[] output, final int position, final int value) {
        for (var i = 0; i < 4; i++) {
            output[position + i] = (byte) (value >>> (8 * i));
        }
        return position + 4;
    }

    /**
     * Whether {@code data[offset, offset + length)} is one byte repeated, which an RLE block holds in one byte.
     *
     * @param data the bytes
     * @param offset the first byte
     * @param length the number of bytes
     * @return whether every byte is the same, and there is at least one
     */
    static boolean repeated(final byte[] data, final int offset, final int length) {
        return length > 0
                && Arrays.mismatch(data, offset, offset + length - 1, data, offset + 1, offset + length) < 0;
    }
}
