package com.libdbm.compress.lz4.internal;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import com.libdbm.compress.Kind;
import com.libdbm.compress.internal.ArrayCompressor;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;

/**
 * Hadoop block framing (Parquet's legacy {@code LZ4} codec): outer blocks of a big-endian 32-bit uncompressed length,
 * each followed by one or more inner chunks of a big-endian 32-bit compressed length and a raw block. Each chunk
 * decodes on its own, so matches cannot reach into an earlier chunk.
 *
 * <p>Input that fails as Hadoop framing is decoded again as one raw block, as older parquet-cpp wrote Parquet's
 * {@code LZ4} pages.
 */
public final class Hadoop {

    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);

    private Hadoop() {
    }

    /**
     * The largest Hadoop-framed output for {@code length} input bytes: one outer block holding one chunk.
     *
     * @param length the input length
     * @return the bound
     */
    public static int bound(final int length) {
        final var bound = 8L + length + length / 255L + 16L;
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("Input too large for one Hadoop LZ4 array: " + length);
        }
        return (int) bound;
    }

    /**
     * A first output size for {@code input}: the sum of its outer blocks' lengths when it is blocks of one chunk each,
     * as Hadoop and Arrow write them, else a few times its length. It is a guess either way, capped by the most the
     * input can decode to; the decoder checks every length.
     *
     * @param input the Hadoop-framed bytes
     * @return the hint
     */
    public static int hint(final byte[] input) {
        final var guess = (int) Math.min(input.length * 3L + 64, Blocks.MAX);
        var total = 0L;
        var ip = 0;
        while (ip < input.length) {
            if (input.length - ip < 8) {
                return guess;
            }
            total += Integer.toUnsignedLong((int) INT.get(input, ip));
            final var size = Integer.toUnsignedLong((int) INT.get(input, ip + 4));
            if (size > input.length - ip - 8L) {
                return guess;
            }
            ip += 8 + (int) size;
        }
        return (int) Math.min(total, Math.min(input.length * 255L + 64, Blocks.MAX));
    }

    /** Writes one outer block holding one chunk, as Arrow writes it. */
    public static final class Writer extends ArrayCompressor {

        private final Encoder encoder;

        /**
         * A writer at {@code level}.
         *
         * @param level the compression level, 1-9
         */
        public Writer(final int level) {
            this.encoder = new Encoder(level);
        }

        @Override
        protected int room(final int length) {
            return bound(length);
        }

        @Override
        protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position) {
            final var count = encoder.encode(input, offset, length, output, position + 8);
            INT.set(output, position, length);
            INT.set(output, position + 4, count);
            return 8 + count;
        }
    }

    /** Reads any number of outer blocks, each of one or more chunks, or else one raw block. */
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
            try {
                return framed(input, offset, length, output, position, capacity);
            } catch (final Malformed error) {
                if (length == 0) {
                    throw error;
                }
                try {
                    return decoder.block(input, offset, length, output, position, position, capacity);
                } catch (final Malformed fallback) {
                    // A raw block that outgrew the buffer may fit a larger one; otherwise the framing's error stands.
                    throw fallback.kind() == Kind.LIMIT && !fallback.hard() ? fallback : error;
                }
            }
        }

        private int framed(final byte[] input, final int offset, final int length, final byte[] output,
                final int position, final int capacity) {
            if (length == 0) {
                throw Malformed.format("Empty LZ4 input");
            }
            final var end = offset + length;
            var ip = offset;
            var op = position;
            while (ip < end) {
                final var total = Integer.toUnsignedLong(u32(input, ip, end));
                ip += 4;
                // At least one chunk per block: Arrow writes one even for empty data.
                var produced = 0L;
                do {
                    final var size = Integer.toUnsignedLong(u32(input, ip, end));
                    ip += 4;
                    if (size > end - ip) {
                        throw Malformed.format("Hadoop LZ4 chunk extends past the input");
                    }
                    // The declared total is checked once a chunk shows the input is Hadoop framing at all.
                    if (produced == 0 && total > limit() - (op - position)) {
                        throw Malformed.exceeded(limit());
                    }
                    final var left = total - produced;
                    final var room = capacity - (op - position);
                    final int count;
                    try {
                        count = decoder.block(input, ip, (int) size, output, op, op, (int) Math.min(left, room));
                    } catch (final Malformed error) {
                        if (error.kind() == Kind.LIMIT) {
                            if (left <= room) {
                                throw Malformed.format("Hadoop LZ4 chunk decodes past its block");
                            }
                            throw Malformed.limit(capacity);
                        }
                        throw error;
                    }
                    ip += (int) size;
                    op += count;
                    produced += count;
                } while (produced < total);
            }
            return op - position;
        }

        private static int u32(final byte[] input, final int ip, final int end) {
            if (end - ip < 4) {
                throw Malformed.format("Truncated Hadoop LZ4 length");
            }
            return (int) INT.get(input, ip);
        }
    }
}
