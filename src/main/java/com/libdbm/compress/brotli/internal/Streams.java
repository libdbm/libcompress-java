package com.libdbm.compress.brotli.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.DecodingStream;
import com.libdbm.compress.internal.EncodingStream;
import com.libdbm.compress.internal.Malformed;

/** The Brotli stream writer and reader. */
public final class Streams {

    private Streams() {
    }

    /**
     * Encodes one stream whose meta-blocks share history. Input is buffered into whole meta-blocks of
     * {@link Emitter#BLOCK} bytes, so the output is the same however writes are split, and the same as
     * {@link Encoder}'s.
     */
    public static final class Writer extends EncodingStream {

        private final int window;
        private final int span;
        private final Emitter emitter;
        private final BitWriter writer = new BitWriter(1024);

        /** The input: stream positions {@code [base, base + length)}. */
        private byte[] buffer = new byte[Emitter.BLOCK];
        private int length;
        private long base;

        /** The stream position of the first byte not yet encoded. */
        private long start;

        /**
         * A writer to {@code sink}.
         *
         * @param sink where the stream goes
         * @param level the level, 1-11
         * @param window {@code WBITS}, 10-24; the stream declares at most {@link Finder#LARGEST}
         */
        public Writer(final OutputStream sink, final int level, final int window) {
            super(sink);
            this.window = Math.min(window, Finder.LARGEST);
            this.span = (1 << this.window) - 16;
            this.emitter = new Emitter(level, this.window, -1);
        }

        @Override
        protected void header() {
            // A few bits, held in the writer until the first meta-block takes them out.
            Emitter.header(writer, window);
        }

        @Override
        protected void encode(final byte[] bytes, final int offset, final int count) throws IOException {
            // A meta-block at a time, so the buffer holds at most two windows and a meta-block however large the write.
            var at = offset;
            final var end = offset + count;
            while (at < end) {
                final var size = Math.min(end - at, Emitter.BLOCK);
                append(bytes, at, size);
                at += size;
                while (base + length - start >= Emitter.BLOCK) {
                    write(start + Emitter.BLOCK);
                    // Each meta-block goes to the sink as it is made, so one large write holds one meta-block's output.
                    drain();
                }
                trim();
            }
        }

        @Override
        protected void finish() throws IOException {
            if (start < base + length) {
                write(base + length);
            }
            Emitter.end(writer);
            drain();
        }

        private void write(final long end) {
            emitter.write(writer, buffer, length, base, start, end);
            start = end;
        }

        private void drain() throws IOException {
            if (writer.length() > 0) {
                sink.write(writer.buffer(), 0, writer.length());
                writer.reset();
            }
        }

        private void append(final byte[] bytes, final int offset, final int count) {
            final var need = length + count;
            if (need > buffer.length) {
                buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, need));
            }
            System.arraycopy(bytes, offset, buffer, length, count);
            length += count;
        }

        /**
         * Drops the input more than a window before the next unencoded byte, once more than a window's worth of it
         * has accumulated, so the copying is amortized.
         */
        private void trim() {
            final var keep = start - span;
            if (keep - base <= span) {
                return;
            }
            final var drop = (int) (keep - base);
            System.arraycopy(buffer, drop, buffer, 0, length - drop);
            length -= drop;
            base += drop;
        }
    }

    /**
     * Decodes a Brotli stream one meta-block at a time as input arrives. When the buffered input ends inside a
     * meta-block, the attempt is undone and retried once the buffer has doubled (or at the end of the input), so the
     * work stays linear in the input however reads are split. It holds the buffered input, the window, and one
     * meta-block's output.
     */
    public static final class Reader extends DecodingStream {

        private final long buffer;
        private State state;
        private byte[] history = new byte[1 << 16];
        private int filled;
        private long produced;
        private int bit;
        private long need;
        private boolean done;

        /**
         * A reader of {@code source}.
         *
         * @param source the Brotli stream
         * @param limit the cumulative output limit
         * @param buffer the most compressed bytes buffered while waiting for a whole meta-block
         */
        public Reader(final InputStream source, final long limit, final long buffer) {
            super(source, limit, buffer);
            this.buffer = buffer;
        }

        @Override
        protected String name() {
            return "Brotli";
        }

        @Override
        protected void decode(final boolean end) {
            while (!done && !ready()) {
                if (!end && length - cursor < need) {
                    break;
                }
                final var reader = new BitReader(input, cursor, length);
                final var saved = state == null ? null : state.save();
                try {
                    if (bit > 0) {
                        reader.bits(bit);
                    }
                    if (state == null) {
                        state = new State(Header.window(reader));
                    } else {
                        block(reader);
                    }
                } catch (final BitReader.Underflow underflow) {
                    if (saved != null) {
                        state.restore(saved);
                    }
                    if (end) {
                        throw Malformed.format("truncated Brotli stream");
                    }
                    // The retry waits for twice the buffered input, capped at the buffer limit.
                    need = Math.min((length - cursor) * 2L, buffer);
                    break;
                }
                final var position = reader.position();
                cursor = (int) (position >>> 3);
                bit = (int) (position & 7);
                need = 0;
            }
            if (done && (cursor < length || bit > 0)) {
                throw Malformed.format("trailing bytes after the stream");
            }
        }

        /** Decodes one meta-block after the history, and makes its bytes readable. */
        private void block(final BitReader reader) {
            final var header = Header.read(reader);
            final var start = filled;
            reserve(header.size());
            filled = state.body(reader, header, history, filled, produced);
            if (header.last()) {
                Header.pad(reader);
                done = true;
            }
            final var count = filled - start;
            if (count > 0) {
                emit(history, start, count);
                produced += count;
            }
            // Keep the window, sliding only once twice the window is held, so the copying is amortized.
            final var window = state.window();
            if (filled > 2 * window) {
                System.arraycopy(history, filled - window, history, 0, window);
                filled = window;
            }
        }

        /** Makes room for {@code count} more bytes of history, failing first if they would pass the limit. */
        private void reserve(final int count) {
            if (count > remaining()) {
                throw exceeded();
            }
            final var size = (long) filled + count;
            if (size > history.length) {
                if (size > Blocks.MAX) {
                    throw exceeded();
                }
                history = Arrays.copyOf(history, (int) Math.min(Math.max(history.length * 2L, size), Blocks.MAX));
            }
        }
    }
}
