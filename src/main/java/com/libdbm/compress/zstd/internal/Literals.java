package com.libdbm.compress.zstd.internal;

import java.util.Arrays;
import com.libdbm.compress.internal.Malformed;

/**
 * Decodes the literals section of a compressed block (RFC 8878 section 3.1.1.3.1): raw, RLE, Huffman-compressed with
 * a tree, or treeless with the previous block's tree. After {@link #decode}, the literals are
 * {@code bytes[start, start + length)}: raw literals stay in the input.
 */
final class Literals {

    private static final int MAX_WEIGHTS = 255;

    private final Huffman huffman = new Huffman();
    private final FSE weightTable = new FSE(6, 12);
    private final BitReader reader = new BitReader();
    private final int[] weights = new int[MAX_WEIGHTS + 1];
    private final int[] counts = new int[12];
    // 16 bytes of slack let the sequence fast loop copy 16-byte literal runs (including run == 0) unconditionally.
    private byte[] buffer = new byte[Frame.MAX_BLOCK + 16];
    private boolean tree;

    /** The literals: the input for raw literals, an internal buffer otherwise. */
    byte[] bytes;

    /** The first literal in {@link #bytes}. */
    int start;

    /** The number of literals. */
    int length;

    /** Forgets the previous block's Huffman tree, at the start of a frame. */
    void reset() {
        tree = false;
    }

    /**
     * Decodes the literals section at {@code data[offset, end)}.
     *
     * @param data the input
     * @param offset the first byte of the section
     * @param end the end of the block
     * @return the offset after the section
     * @throws Malformed for an invalid section
     */
    int decode(final byte[] data, final int offset, final int end) {
        if (offset >= end) {
            throw Malformed.format("Invalid literals section");
        }
        final var header = data[offset] & 0xFF;
        final var type = header & 0x03;
        final var format = (header >> 2) & 0x03;
        if (type == 0 || type == 1) {
            final int size;
            final int skip;
            switch (format) {
                case 0, 2 -> {
                    size = (header >> 3) & 0x1F;
                    skip = 1;
                }
                case 1 -> {
                    if (offset + 1 >= end) {
                        throw Malformed.format("Literals header exceeds block boundary");
                    }
                    size = ((header >> 4) & 0x0F) | (data[offset + 1] & 0xFF) << 4;
                    skip = 2;
                }
                default -> {
                    if (offset + 2 >= end) {
                        throw Malformed.format("Literals header exceeds block boundary");
                    }
                    size = (((header >> 4) & 0x0F) | (data[offset + 1] & 0xFF) << 4 | (data[offset + 2] & 0xFF) << 12)
                            & 0xFFFFF;
                    skip = 3;
                }
            }
            check(size);
            final var at = offset + skip;
            if (type == 0) {
                if (size > end - at) {
                    throw Malformed.format("Raw literals extend beyond block boundary");
                }
                bytes = data;
                start = at;
                length = size;
                return at + size;
            }
            if (at >= end) {
                throw Malformed.format("RLE byte missing");
            }
            Arrays.fill(buffer, 0, size, data[at]);
            bytes = buffer;
            start = 0;
            length = size;
            return at + 1;
        }
        final int skip;
        final int streams;
        final int width;
        switch (format) {
            case 0 -> {
                skip = 3;
                streams = 1;
                width = 10;
            }
            case 1 -> {
                skip = 3;
                streams = 4;
                width = 10;
            }
            case 2 -> {
                skip = 4;
                streams = 4;
                width = 14;
            }
            default -> {
                skip = 5;
                streams = 4;
                width = 18;
            }
        }
        if (offset + skip > end) {
            throw Malformed.format("Literals header extends beyond block boundary");
        }
        var value = 0L;
        for (var i = 0; i < skip; i++) {
            value |= (long) (data[offset + i] & 0xFF) << (8 * i);
        }
        final var range = (1L << width) - 1;
        final var size = (int) ((value >>> 4) & range);
        final var compressed = (int) ((value >>> (4 + width)) & range);
        check(size);
        if (streams == 4 && size < 6) {
            throw Malformed.format("4-stream Huffman literals need at least 6, got " + size);
        }
        final var payload = offset + skip;
        final var stop = payload + compressed;
        if (stop > end) {
            throw Malformed.format("Compressed literals extend beyond block boundary");
        }
        bytes = buffer;
        start = 0;
        length = size;
        if (type == 3 && !tree) {
            throw Malformed.format("Treeless Huffman mode requires previous tree");
        }
        if (size == 0) {
            return stop;
        }
        var at = payload;
        if (type == 2) {
            at = weights(data, at, stop);
            tree = true;
        }
        if (streams == 1) {
            huffman.single(data, at, stop, buffer, 0, size);
        } else {
            huffman.quad(data, at, stop, buffer, 0, size);
        }
        return stop;
    }

    private static void check(final int size) {
        if (size > Frame.MAX_BLOCK) {
            throw Malformed.format("Literals size " + size + " exceeds maximum block size " + Frame.MAX_BLOCK);
        }
    }

    /** Reads the Huffman tree description at {@code data[offset]} and builds the table; returns the offset after it. */
    private int weights(final byte[] data, final int offset, final int limit) {
        if (offset >= limit) {
            throw Malformed.format("Missing Huffman weights header");
        }
        final var header = data[offset] & 0xFF;
        final var at = offset + 1;
        if (header < 128) {
            final var stop = at + header;
            if (stop > limit) {
                throw Malformed.format("FSE Huffman stream exceeds data length");
            }
            huffman.build(weights, fse(data, at, stop));
            return stop;
        }
        final var count = header - 127;
        final var bytes = (count + 1) / 2;
        if (at + bytes > limit) {
            throw Malformed.format("Not enough data for Huffman weights");
        }
        for (var i = 0; i < count; i += 2) {
            final var value = data[at + i / 2] & 0xFF;
            weights[i] = value >> 4;
            if (i + 1 < count) {
                weights[i + 1] = value & 0x0F;
            }
        }
        huffman.build(weights, count);
        return at + bytes;
    }

    /** Decodes FSE-compressed Huffman weights from {@code data[offset, end)}; returns their number. */
    private int fse(final byte[] data, final int offset, final int end) {
        final var packed = FSE.counts(data, offset, end, counts, 11, 6);
        final var log = (int) (packed & 0xFF);
        weightTable.build(counts, 12, log);
        reader.reset(data, (int) (packed >>> 8), end);
        var one = reader.read(log);
        var two = reader.read(log);
        var endOfStream = reader.load();
        if (reader.overflow()) {
            throw Malformed.format("FSE weight stream truncated in initial states");
        }
        var count = 0;
        while (!endOfStream && count < MAX_WEIGHTS - 3) {
            for (var i = 0; i < 4; i++) {
                final var state = (i & 1) == 0 ? one : two;
                weights[count++] = weightTable.symbols[state];
                final var next = weightTable.baselines[state] + reader.read(weightTable.bits[state]);
                if ((i & 1) == 0) {
                    one = next;
                } else {
                    two = next;
                }
            }
            endOfStream = reader.load();
        }
        while (true) {
            if (count > MAX_WEIGHTS - 2) {
                throw Malformed.format("FSE weight decode: more than " + MAX_WEIGHTS + " Huffman weights");
            }
            weights[count++] = weightTable.symbols[one];
            one = weightTable.baselines[one] + reader.read(weightTable.bits[one]);
            reader.load();
            if (reader.overflow()) {
                weights[count++] = weightTable.symbols[two];
                break;
            }
            weights[count++] = weightTable.symbols[two];
            two = weightTable.baselines[two] + reader.read(weightTable.bits[two]);
            reader.load();
            if (reader.overflow()) {
                if (count >= MAX_WEIGHTS) {
                    throw Malformed.format("FSE weight decode: more than " + MAX_WEIGHTS + " Huffman weights");
                }
                weights[count++] = weightTable.symbols[one];
                break;
            }
        }
        return count;
    }
}
