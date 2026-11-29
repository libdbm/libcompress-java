package org.libdbm.compress.brotli.internal;

import org.libdbm.compress.internal.ArrayCompressor;
import org.libdbm.compress.internal.Blocks;

/**
 * Encodes a whole buffer as one Brotli stream (RFC 7932) in meta-blocks of {@link Emitter#BLOCK} bytes, each
 * compressed with one block type per category, or stored when that is smaller. An encoder keeps its match finder
 * and output buffer between calls, so a reused one allocates only when an input needs a larger finder than it has.
 */
public final class Encoder extends ArrayCompressor {

    /**
     * The stream position past which the next call starts again from a new finder, so that positions relative to an
     * input's array stay within 32 bits.
     */
    private static final long RESTART = 1L << 29;

    private final int level;
    private final int window;
    private final BitWriter writer = new BitWriter(64);
    private Emitter emitter;

    /** The stream position the next call starts at: past every position the finder holds. */
    private long next;

    /**
     * An encoder.
     *
     * @param level the level, 1-11
     * @param window {@code WBITS}, 10-24; the stream declares at most {@link Finder#LARGEST}
     */
    public Encoder(final int level, final int window) {
        this.level = level;
        this.window = Math.min(window, Finder.LARGEST);
    }

    /**
     * The most bytes {@code length} input bytes encode to: the stored form, with a meta-block header of at most 5
     * bytes (with its padding) per meta-block, and the stream header and end.
     *
     * @param length the input length
     * @return the bound
     * @throws IllegalArgumentException if the bound does not fit an array
     */
    public static int bound(final int length) {
        final var blocks = Math.max(1, ((long) length + Emitter.BLOCK - 1) / Emitter.BLOCK);
        final var bound = length + 5 * blocks + 3;
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("length " + length + " has no Brotli bound that fits an array");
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
        // The emitter is kept while its finder is large enough; each call starts past the previous call's stream.
        if (emitter == null || Finder.bits(window, length) > emitter.bits() || next > RESTART) {
            emitter = new Emitter(level, window, length);
            next = 0;
        }
        emitter.restart(next);
        writer.clear();
        Emitter.header(writer, window);
        for (var start = 0; start < length; start += Emitter.BLOCK) {
            final var end = Math.min(start + Emitter.BLOCK, length);
            emitter.write(writer, input, offset + length, next - offset, next + start, next + end);
        }
        next += length;
        Emitter.end(writer);
        System.arraycopy(writer.buffer(), 0, output, position, writer.length());
        return writer.length();
    }
}
