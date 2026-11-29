package org.libdbm.compress.deflate.internal;

import org.libdbm.compress.internal.BlockDecompressor;
import org.libdbm.compress.internal.Malformed;

/** Decodes one raw DEFLATE stream, which must fill the input: bytes after the final block are malformed. */
public final class Raw extends BlockDecompressor {

    private final Inflater inflater = new Inflater();

    /**
     * A decoder whose output never exceeds {@code limit} bytes.
     *
     * @param limit the decode limit
     */
    public Raw(final long limit) {
        super(limit);
    }

    @Override
    protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position, final int capacity) {
        final var count = inflater.inflate(input, offset, offset + length, output, position, capacity);
        final var trailing = length - inflater.consumed();
        if (trailing != 0) {
            throw Malformed.format(trailing + " bytes after the final DEFLATE block");
        }
        return count;
    }
}
