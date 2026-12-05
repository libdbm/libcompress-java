package com.libdbm.compress.brotli.internal;

import java.util.Arrays;
import com.libdbm.compress.ErrorDetails;
import com.libdbm.compress.Kind;
import com.libdbm.compress.Result;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;

/**
 * Decodes one whole Brotli stream (RFC 7932) into the caller's buffer, which holds the stream's history. Bytes after
 * the stream are an error.
 */
public final class Decoder extends BlockDecompressor {

    private final State state = new State(16);

    /** The output of the decode in progress, which {@link #whole} may replace with a larger copy. */
    private byte[] buffer;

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
        buffer = output;
        try {
            return stream(input, offset, length, position, capacity, false);
        } finally {
            buffer = null;
        }
    }

    /**
     * Decodes the whole stream {@code input} into a buffer that starts at {@code hint} bytes and grows between
     * meta-blocks, where nothing is half written, so a stream larger than the guess is never decoded twice.
     *
     * @param input the stream
     * @param hint the first buffer size
     * @return the decoded bytes, or the failure
     */
    public Result<byte[], ErrorDetails> whole(final byte[] input, final int hint) {
        final var cap = (int) Math.min(limit(), Blocks.MAX);
        buffer = new byte[Math.min(Math.max(hint, 0), cap)];
        try {
            final var count = stream(input, 0, input.length, 0, cap, true);
            return Result.ok(count == buffer.length ? buffer : Arrays.copyOf(buffer, count));
        } catch (final Malformed error) {
            if (error.kind() == Kind.LIMIT && !error.hard() && cap < limit()) {
                return Result.fail(Kind.LIMIT, Malformed.largest().getMessage());
            }
            return Result.fail(error.kind(), error.getMessage());
        } finally {
            buffer = null;
        }
    }

    /**
     * Decodes into {@link #buffer} from {@code position}, at most {@code capacity} bytes; when {@code grow}, a
     * meta-block that does not fit replaces the buffer with a larger copy first.
     */
    private int stream(final byte[] input, final int offset, final int length, final int position,
            final int capacity, final boolean grow) {
        final var reader = new BitReader(input, offset, offset + length);
        final var end = position + capacity;
        var at = position;
        try {
            state.reset(Header.window(reader));
            var last = false;
            while (!last) {
                final var header = Header.read(reader);
                last = header.last();
                if (header.size() > end - at) {
                    throw Malformed.limit(capacity);
                }
                if (grow && header.size() > buffer.length - at) {
                    final var need = at + header.size();
                    buffer = Arrays.copyOf(buffer, (int) Math.min(Math.max(need, buffer.length * 2L), end));
                }
                at = state.body(reader, header, buffer, at, at - position);
            }
            Header.pad(reader);
            if (!reader.done()) {
                throw Malformed.format("Trailing bytes after the stream");
            }
            return at - position;
        } catch (final BitReader.Underflow underflow) {
            throw Malformed.format(underflow.getMessage());
        }
    }
}
