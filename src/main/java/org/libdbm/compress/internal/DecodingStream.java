package org.libdbm.compress.internal;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Objects;
import org.libdbm.compress.CompressionException;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Kind;

/**
 * The decompressing {@link InputStream} every framed codec returns from {@code Codec.input}. Compressed input is read
 * from the source into a pending buffer, capped at the {@code buffer} limit; {@link #decode(boolean)} consumes it and
 * {@link #emit(byte[], int, int)}s decoded bytes, which reads then drain. Decoding is lazy: a decoder stops once
 * output is {@link #ready()}, and the source is read only when the pending input holds nothing more to decode, so
 * at most about one block of output is buffered. Output is capped cumulatively at {@code limit}. A
 * {@link Malformed} from the decoder is thrown as a {@link CompressionException} once the output decoded before it
 * has been read, and the stream then stays failed. So does a source that returns no bytes {@link #STALLS} times in a
 * row.
 */
public abstract class DecodingStream extends InputStream {

    /**
     * How many reads in a row may return 0 before the source is treated as broken. {@link InputStream#read(byte[],
     * int, int)} must block or return -1 for a non-empty request, so a well-behaved source never returns 0.
     */
    public static final int STALLS = 16;

    private static final int READ = 64 * 1024;

    /** The pending compressed input: valid bytes are {@code input[cursor, length)}. */
    protected byte[] input = new byte[READ];

    /** The first pending byte. */
    protected int cursor;

    /** The end of the pending bytes. */
    protected int length;

    private final InputStream source;
    private final long limit;
    private final long buffer;
    private final byte[] single = new byte[1];
    private byte[] output = new byte[READ];
    private byte[] hold = new byte[0];
    private int held;
    private int head;
    private int tail;
    private long produced;
    private boolean ended;
    private boolean finished;
    private boolean empty = true;
    private boolean closed;
    private int stalls;
    private IOException failure;

    /**
     * A stream decoding {@code source}.
     *
     * @param source the compressed bytes
     * @param limit the cumulative output limit
     * @param buffer the most compressed bytes buffered while waiting for a whole block
     */
    protected DecodingStream(final InputStream source, final long limit, final long buffer) {
        this.source = Objects.requireNonNull(source, "source");
        this.limit = limit;
        this.buffer = buffer;
    }

    @Override
    public final int read() throws IOException {
        return read(single, 0, 1) < 0 ? -1 : single[0] & 0xFF;
    }

    @Override
    public final int read(final byte[] bytes, final int offset, final int count) throws IOException {
        Objects.checkFromIndexSize(offset, count, bytes.length);
        if (closed) {
            throw new IOException("stream closed");
        }
        if (count == 0) {
            return 0;
        }
        while (head == tail) {
            if (failure != null) {
                throw failure;
            }
            if (finished) {
                return -1;
            }
            step();
        }
        final var size = Math.min(count, tail - head);
        System.arraycopy(output, head, bytes, offset, size);
        head += size;
        return size;
    }

    @Override
    public final int available() {
        return tail - head;
    }

    @Override
    public final void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        head = 0;
        tail = 0;
        cursor = 0;
        length = 0;
        input = null;
        output = null;
        hold = null;
        source.close();
    }

    /** Decodes the pending input, reading the source first only when that input holds nothing more to decode. */
    private void step() throws IOException {
        try {
            decode(ended);
            if (head != tail) {
                return;
            }
            if (ended) {
                finished = true;
                if (empty) {
                    throw Malformed.format(name() + " stream is empty");
                }
                return;
            }
            // Only the input the decoder could not consume counts: it is waiting for the rest of a block.
            if (length - cursor > buffer) {
                throw new Malformed(Kind.LIMIT, "buffered compressed input exceeds the limit of " + buffer
                        + " bytes");
            }
        } catch (final Malformed error) {
            // Output decoded before the failure stays readable; the failure is thrown once it is drained.
            failure = new CompressionException(new ErrorDetails(error.kind(), error.getMessage()));
            return;
        }
        fill();
    }

    /** Reads more compressed input from the source, or notes that it has ended. */
    private void fill() throws IOException {
        if (length == input.length) {
            if (cursor > 0) {
                System.arraycopy(input, cursor, input, 0, length - cursor);
                length -= cursor;
                cursor = 0;
            } else if (input.length < Blocks.MAX) {
                input = Arrays.copyOf(input, (int) Math.min(input.length * 2L, Blocks.MAX));
            } else {
                // The pending block does not fit in the largest array, whatever the buffer limit allows.
                failure = new CompressionException(new ErrorDetails(Kind.LIMIT,
                        "buffered compressed input exceeds the limit of " + Blocks.MAX + " bytes"));
                return;
            }
        }
        final var slack = buffer - (length - cursor);
        final var room = (int) Math.min(input.length - length, slack == Long.MAX_VALUE ? Long.MAX_VALUE : slack + 1);
        final var count = source.read(input, length, Math.max(1, room));
        if (count == 0) {
            if (++stalls == STALLS) {
                failure = new IOException("source returned no bytes " + STALLS + " times in a row");
            }
            return;
        }
        stalls = 0;
        if (count < 0) {
            ended = true;
            return;
        }
        empty = false;
        length += count;
    }

    /**
     * Whether decoded output is waiting to be read; a decoder stops once it is, so that each read decodes about one
     * block.
     *
     * @return whether output is buffered
     */
    protected final boolean ready() {
        return head != tail;
    }

    /**
     * The bytes of output this stream may still produce under its limit, counting bytes {@link #hold held}.
     *
     * @return the remaining budget
     */
    protected final long remaining() {
        return limit - produced - held;
    }

    /**
     * The failure for output beyond the limit, naming the configured limit rather than the budget left.
     *
     * @return the exception to throw
     */
    protected final Malformed exceeded() {
        return Malformed.limit(limit);
    }

    /**
     * The codec's name, for messages.
     *
     * @return the name, as {@code "LZ4"}
     */
    protected abstract String name();

    /**
     * Decodes the pending input, advancing {@link #cursor}, until output is {@link #ready()} or the input holds
     * nothing more to decode. It is called again after each read of the output, so the checks that the input ends
     * cleanly apply only when it returns with nothing ready.
     *
     * @param end whether the source is exhausted, so the input must end here
     * @throws Malformed for bad input, output beyond the limit, or input that ends inside a frame
     */
    protected abstract void decode(boolean end);

    /**
     * Makes {@code bytes[offset, offset + count)} readable, counting them against the limit.
     *
     * @param bytes the decoded bytes
     * @param offset the first byte
     * @param count the number of bytes
     * @throws Malformed when the limit would be exceeded
     */
    protected final void emit(final byte[] bytes, final int offset, final int count) {
        if (count > limit - produced) {
            throw Malformed.limit(limit);
        }
        produced += count;
        if (head == tail) {
            head = 0;
            tail = 0;
        }
        if (output.length - tail < count) {
            System.arraycopy(output, head, output, 0, tail - head);
            tail -= head;
            head = 0;
            if (output.length - tail < count) {
                final var need = (long) tail + count;
                if (need > Blocks.MAX) {
                    throw Malformed.largest();
                }
                output = Arrays.copyOf(output, (int) Math.min(Math.max(output.length * 2L, need), Blocks.MAX));
            }
        }
        System.arraycopy(bytes, offset, output, tail, count);
        tail += count;
    }

    /**
     * Keeps {@code bytes[offset, offset + count)} back until {@link #release()}, for a verified stream whose output
     * waits for its frame's checksum. The caller checks the limit, through {@link #remaining()}.
     *
     * @param bytes the decoded bytes
     * @param offset the first byte
     * @param count the number of bytes
     * @throws Malformed when the held bytes would not fit in the largest array
     */
    protected final void hold(final byte[] bytes, final int offset, final int count) {
        if (hold.length - held < count) {
            final var need = (long) held + count;
            if (need > Blocks.MAX) {
                throw Malformed.largest();
            }
            hold = Arrays.copyOf(hold, (int) Math.min(Math.max(hold.length * 2L, need), Blocks.MAX));
        }
        System.arraycopy(bytes, offset, hold, held, count);
        held += count;
    }

    /** Makes the {@link #hold held} bytes readable, once their frame has validated. */
    protected final void release() {
        if (held > 0) {
            final var count = held;
            held = 0;
            hold = adopt(hold, count);
        }
    }

    /**
     * Makes {@code bytes[0, count)} readable without copying when the output buffer is empty, returning the previous
     * buffer for reuse by the caller.
     *
     * @param bytes the owned buffer holding the decoded bytes
     * @param count the number of valid bytes
     * @return a buffer the caller may reuse
     * @throws Malformed when the limit would be exceeded
     */
    protected final byte[] adopt(final byte[] bytes, final int count) {
        if (count > limit - produced) {
            throw Malformed.limit(limit);
        }
        if (head == tail) {
            produced += count;
            final var previous = output;
            output = bytes;
            head = 0;
            tail = count;
            return previous;
        }
        emit(bytes, 0, count);
        return bytes;
    }
}
