package com.libdbm.compress.deflate.internal;

import com.libdbm.compress.internal.BlockDecompressor;

/**
 * Decodes one raw DEFLATE stream. Bytes after the final block are ignored, as zlib and {@link java.util.zip.Inflater}
 * ignore them.
 */
public final class Raw extends BlockDecompressor {

    private final Inflater inflater;

    /**
     * A decoder whose output never exceeds {@code limit} bytes.
     *
     * @param limit the decode limit
     * @param partial whether a truncated stream decodes to the bytes it holds rather than failing
     */
    public Raw(final long limit, final boolean partial) {
        super(limit);
        this.inflater = new Inflater(partial);
    }

    @Override
    protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position, final int capacity) {
        return inflater.inflate(input, offset, offset + length, output, position, capacity);
    }
}
