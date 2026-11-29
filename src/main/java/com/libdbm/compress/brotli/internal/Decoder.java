package com.libdbm.compress.brotli.internal;

import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;

/**
 * Decodes one whole Brotli stream (RFC 7932) into the caller's buffer, which holds the stream's history. Bytes after
 * the stream are an error.
 */
public final class Decoder extends BlockDecompressor {

    /**
     * A decoder whose output never exceeds {@code limit} bytes.
     *
     * @param limit the decode limit
     */
    public Decoder(final long limit) {
        super(limit);
    }

    /**
     * A first output size for a stream of unknown decoded size: four times its length.
     *
     * @param input the stream
     * @return the size to try first
     */
    public static int hint(final byte[] input) {
        return (int) Math.min(input.length * 4L, Blocks.MAX);
    }

    @Override
    protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
            final int position, final int capacity) {
        final var reader = new BitReader(input, offset, offset + length);
        final var end = position + capacity;
        var at = position;
        try {
            final var state = new State(Header.window(reader));
            var last = false;
            while (!last) {
                final var header = Header.read(reader);
                last = header.last();
                if (header.size() > end - at) {
                    throw Malformed.limit(capacity);
                }
                at = state.body(reader, header, output, at, at - position);
            }
            Header.pad(reader);
            if (!reader.done()) {
                throw Malformed.format("trailing bytes after the stream");
            }
            return at - position;
        } catch (final BitReader.Underflow underflow) {
            throw Malformed.format(underflow.getMessage());
        }
    }
}
