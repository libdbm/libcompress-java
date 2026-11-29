package org.libdbm.compress.deflate.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;
import org.libdbm.compress.CompressionException;
import org.libdbm.compress.ErrorDetails;
import org.libdbm.compress.Kind;
import org.libdbm.compress.internal.Bits;
import org.libdbm.compress.internal.Blocks;
import org.libdbm.compress.internal.EncodingStream;
import org.libdbm.compress.internal.Malformed;

/**
 * GZIP streams. The writer buffers input into 65535-byte blocks, each tokenized with the 32KB before it as history, so
 * the output does not depend on how writes are split. The reader decodes members incrementally with {@link Flow},
 * keeping a 32KB window.
 */
public final class Streams {

    private static final int BLOCK = 65535;
    private static final int MAX_MATCH = 258;

    private Streams() {
    }

    /** Writes one GZIP member. */
    public static final class Writer extends EncodingStream {

        private final byte[] header;
        private final LZ77 finder;
        private final Block blocks = new Block();
        private final Bits bits = new Bits();
        private final CRC32 crc = new CRC32();
        private byte[] buffer = new byte[0];
        private int start;
        private int length;
        private long size;

        /**
         * A writer to {@code sink}.
         *
         * @param sink where the member goes
         * @param level the compression level, 1-9
         * @param header the member header
         */
        public Writer(final OutputStream sink, final int level, final byte[] header) {
            super(sink);
            this.header = header;
            this.finder = new LZ77(level);
        }

        @Override
        protected void header() throws IOException {
            sink.write(header);
        }

        @Override
        protected void encode(final byte[] data, final int offset, final int count) throws IOException {
            crc.update(data, offset, count);
            size += count;
            var position = offset;
            final var end = offset + count;
            while (position < end) {
                final var need = BLOCK + MAX_MATCH - (length - start);
                final var chunk = Math.min(need, end - position);
                if (length + chunk > buffer.length) {
                    buffer = Arrays.copyOf(buffer, Math.max(buffer.length * 2, length + chunk));
                }
                System.arraycopy(data, position, buffer, length, chunk);
                length += chunk;
                position += chunk;
                while (length - start >= BLOCK + MAX_MATCH) {
                    block(start + BLOCK, false);
                    // Each block goes to the sink as it is made, so one large write holds one block's output.
                    emit();
                }
            }
        }

        @Override
        protected void finish() throws IOException {
            while (length - start > BLOCK) {
                block(start + BLOCK, false);
            }
            if (size == 0) {
                // An empty stored block, as compress writes for empty input.
                Block.stored(bits, buffer, 0, 0, true);
            } else {
                block(length, true);
            }
            bits.align();
            emit();
            final var trailer = new byte[8];
            final var value = (int) crc.getValue();
            for (var i = 0; i < 4; i++) {
                trailer[i] = (byte) (value >>> (8 * i));
                trailer[4 + i] = (byte) (size >>> (8 * i));
            }
            sink.write(trailer);
        }

        private void block(final int limit, final boolean last) {
            finder.reset();
            finder.insert(buffer, Math.max(0, start - LZ77.WINDOW), start, length);
            final var stop = finder.tokenize(buffer, start, limit, length);
            blocks.block(bits, finder.tokens(), finder.count(), buffer, start, stop - start, last);
            start = stop;
            final var drop = start - LZ77.WINDOW;
            if (drop > 0) {
                System.arraycopy(buffer, drop, buffer, 0, length - drop);
                length -= drop;
                start -= drop;
            }
        }

        private void emit() throws IOException {
            bits.drain(sink);
        }
    }

    /** Decodes concatenated members incrementally, bounded by the limit across all of them. */
    public static final class Reader extends InputStream {

        private final InputStream source;
        private final Flow flow;
        private final long limit;
        private final long buffer;
        private final boolean verified;
        private final CRC32 crc = new CRC32();
        private final byte[] single = new byte[1];
        private final byte[] scratch = new byte[8];
        private byte[] fields = new byte[64];
        private int taken;
        private byte[] hold = new byte[0];
        private int held;
        private int head;
        private int tail;
        private byte[] ready = new byte[0];
        private long produced;
        private long size;
        private boolean member;
        private boolean done;
        private boolean closed;
        private IOException failure;

        /**
         * A reader of {@code source}.
         *
         * @param source the members
         * @param limit the cumulative output limit
         * @param buffer the most header bytes buffered while parsing a member header
         * @param verified whether each member's output is held until its trailer validates
         */
        public Reader(final InputStream source, final long limit, final long buffer, final boolean verified) {
            this.source = Objects.requireNonNull(source, "source");
            this.flow = new Flow(source);
            this.limit = limit;
            this.buffer = buffer;
            this.verified = verified;
        }

        @Override
        public int read() throws IOException {
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(final byte[] bytes, final int offset, final int count) throws IOException {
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
                if (done) {
                    return -1;
                }
                // A failure is kept, and thrown once the bytes decoded before it are read: a failed source stays
                // failed, since a later read would resume a member from inconsistent state.
                try {
                    step();
                } catch (final Malformed error) {
                    failure = new CompressionException(new ErrorDetails(error.kind(), error.getMessage()));
                } catch (final IOException error) {
                    failure = error;
                }
            }
            final var length = Math.min(count, tail - head);
            System.arraycopy(ready, head, bytes, offset, length);
            head += length;
            return length;
        }

        @Override
        public int available() {
            return tail - head;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            head = 0;
            tail = 0;
            ready = null;
            hold = null;
            source.close();
        }

        private void step() throws IOException {
            if (!member) {
                if (!flow.more()) {
                    if (!flow.seen()) {
                        throw Malformed.format("GZIP stream is empty");
                    }
                    done = true;
                    return;
                }
                header();
                flow.start();
                crc.reset();
                size = 0;
                member = true;
            }
            flow.slide();
            final var from = flow.filled;
            final var ended = flow.inflate();
            final var count = flow.filled - from;
            if (count > limit - produced - held) {
                throw Malformed.limit(limit);
            }
            crc.update(flow.window, from, count);
            size += count;
            if (verified) {
                if (hold.length - held < count) {
                    final var need = (long) held + count;
                    if (need > Blocks.MAX) {
                        throw Malformed.largest();
                    }
                    hold = Arrays.copyOf(hold, (int) Math.min(Math.max(hold.length * 2L, need), Blocks.MAX));
                }
                System.arraycopy(flow.window, from, hold, held, count);
                held += count;
            } else {
                offer(flow.window, from, count);
            }
            if (ended) {
                flow.align();
                for (var i = 0; i < 8; i++) {
                    scratch[i] = (byte) flow.octet();
                }
                Member.trailer(scratch, 0, (int) crc.getValue(), size);
                if (held > 0) {
                    final var swap = ready;
                    ready = hold;
                    hold = swap;
                    produced += held;
                    head = 0;
                    tail = held;
                    held = 0;
                }
                member = false;
            }
        }

        private void offer(final byte[] bytes, final int offset, final int count) {
            produced += count;
            if (ready.length < count) {
                ready = new byte[Math.max(count, 65536)];
            }
            System.arraycopy(bytes, offset, ready, 0, count);
            head = 0;
            tail = count;
        }

        /**
         * Reads a member header, following its flags to find its end, and checks it with {@link Member#parse}: once
         * after the fixed 10 bytes, so a bad magic number or method fails before any flag is trusted, and once
         * whole, for the header CRC. Each byte is read once, and at most {@code buffer} are held.
         */
        private void header() throws IOException {
            taken = 0;
            for (var i = 0; i < 10; i++) {
                take();
            }
            Member.parse(fields, 0, 10);
            final var flags = fields[3] & 0xFF;
            if ((flags & Member.FEXTRA) != 0) {
                final var extra = take() | take() << 8;
                for (var i = 0; i < extra; i++) {
                    take();
                }
            }
            if ((flags & Member.FNAME) != 0) {
                while (take() != 0) {
                    // The file name, up to its zero byte.
                }
            }
            if ((flags & Member.FCOMMENT) != 0) {
                while (take() != 0) {
                    // The comment, up to its zero byte.
                }
            }
            if ((flags & Member.FHCRC) != 0) {
                take();
                take();
            }
            Member.parse(fields, 0, taken);
        }

        /** Reads the next header byte into {@link #fields} and returns it, failing past {@code buffer} bytes. */
        private int take() throws IOException {
            if (taken >= Math.min(buffer, Blocks.MAX)) {
                throw new Malformed(Kind.LIMIT, "buffered compressed input exceeds the limit of " + buffer + " bytes");
            }
            final int value;
            try {
                value = flow.octet();
            } catch (final Malformed truncated) {
                throw Malformed.format("truncated GZIP header");
            }
            if (taken == fields.length) {
                fields = Arrays.copyOf(fields, (int) Math.min(fields.length * 2L, Blocks.MAX));
            }
            fields[taken++] = (byte) value;
            return value;
        }
    }
}
