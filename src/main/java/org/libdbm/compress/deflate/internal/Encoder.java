package org.libdbm.compress.deflate.internal;

import org.libdbm.compress.internal.ArrayCompressor;
import org.libdbm.compress.internal.Bits;
import org.libdbm.compress.internal.Blocks;

/**
 * The raw DEFLATE encoder: input is tokenized 65535 bytes at a time, matches reach back into earlier blocks, and each
 * block is written stored, fixed or dynamic.
 */
public final class Encoder extends ArrayCompressor {

    private static final int BLOCK = 65535;

    private final LZ77 finder;
    private final Block writer = new Block();
    private final Bits bits = new Bits();

    /**
     * An encoder at {@code level}.
     *
     * @param level the compression level, 1-9
     */
    public Encoder(final int level) {
        this.finder = new LZ77(level);
    }

    /**
     * The largest raw DEFLATE output for {@code length} input bytes: every block stored, each in at most two stored
     * blocks of five header bytes.
     *
     * @param length the input length
     * @return the bound
     */
    public static int bound(final int length) {
        final var blocks = Math.max(1, (length + (long) BLOCK - 1) / BLOCK);
        final var bound = length + 10 * blocks + 16;
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("input too large for one DEFLATE array: " + length);
        }
        return (int) bound;
    }

    @Override
    protected int room(final int length) {
        return bound(length);
    }

    @Override
    protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position) {
        bits.clear();
        write(bits, input, offset, length);
        final var bytes = bits.bytes();
        System.arraycopy(bytes, 0, output, position, bits.length());
        return bits.length();
    }

    /**
     * Writes {@code input[offset, offset + length)} as a complete raw DEFLATE stream to {@code bits}.
     *
     * @param bits the destination
     * @param input the source
     * @param offset the first byte
     * @param length the number of bytes
     */
    void write(final Bits bits, final byte[] input, final int offset, final int length) {
        finder.reset();
        if (length == 0) {
            Block.stored(bits, input, offset, 0, true);
            return;
        }
        final var end = offset + length;
        var at = offset;
        while (at < end) {
            final var limit = Math.min(at + BLOCK, end);
            final var stop = finder.tokenize(input, at, limit, end);
            writer.block(bits, finder.tokens(), finder.count(), input, at, stop - at, stop >= end);
            at = stop;
        }
    }
}
