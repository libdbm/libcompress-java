package org.libdbm.compress.snappy.internal;

import static org.libdbm.compress.internal.Views.INT;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.CRC32C;
import org.libdbm.compress.Kind;
import org.libdbm.compress.internal.DecodingStream;
import org.libdbm.compress.internal.EncodingStream;
import org.libdbm.compress.internal.Malformed;

/**
 * Snappy framing streams: the writer buffers input into chunks of the chunk size, so its output equals the block
 * codec's; the reader decodes a chunk at a time.
 */
public final class Streams {

    private Streams() {
    }

    /** Writes the stream identifier, then each chunk as it fills. */
    public static final class Writer extends EncodingStream {

        private final Encoder encoder = new Encoder();
        private final CRC32C crc = new CRC32C();
        private final byte[] pending;
        private final byte[] scratch;
        private int filled;

        /**
         * A writer to {@code sink}.
         *
         * @param sink where the framed stream goes
         * @param chunk the chunk size, 1 to 64KB
         */
        public Writer(final OutputStream sink, final int chunk) {
            super(sink);
            this.pending = new byte[chunk];
            this.scratch = new byte[8 + Encoder.bound(chunk)];
        }

        @Override
        protected void header() throws IOException {
            sink.write(Framed.identifier());
        }

        @Override
        protected void encode(final byte[] bytes, final int offset, final int length) throws IOException {
            var position = offset;
            final var end = offset + length;
            while (position < end) {
                final var count = Math.min(pending.length - filled, end - position);
                System.arraycopy(bytes, position, pending, filled, count);
                filled += count;
                position += count;
                if (filled == pending.length) {
                    emit();
                }
            }
        }

        @Override
        protected void finish() throws IOException {
            if (filled > 0) {
                emit();
            }
        }

        private void emit() throws IOException {
            sink.write(scratch, 0, Framed.chunk(encoder, crc, pending, 0, filled, scratch, 0));
            filled = 0;
        }
    }

    /** Decodes a framed stream, or several concatenated, one chunk at a time. */
    public static final class Reader extends DecodingStream {

        private final CRC32C crc = new CRC32C();
        private byte[] scratch = new byte[Framed.CHUNK];
        private boolean seen;
        private long offset;
        private long skipping;

        /**
         * A reader of {@code source}.
         *
         * @param source the framed stream
         * @param limit the cumulative output limit
         * @param buffer the most compressed bytes buffered
         */
        public Reader(final InputStream source, final long limit, final long buffer) {
            super(source, limit, buffer);
        }

        @Override
        protected String name() {
            return "Snappy";
        }

        @Override
        protected void decode(final boolean end) {
            while (true) {
                if (skipping > 0) {
                    final var count = (int) Math.min(length - cursor, skipping);
                    cursor += count;
                    offset += count;
                    skipping -= count;
                    if (skipping > 0) {
                        break;
                    }
                }
                if (length - cursor < 4) {
                    break;
                }
                final var type = input[cursor] & 0xFF;
                final var size = (int) INT.get(input, cursor) >>> 8;
                if (!seen && type != 0xFF) {
                    throw Malformed.format("chunk type 0x" + Integer.toHexString(type) + " at offset " + offset
                            + " before stream identifier");
                }
                Framed.header(type, size, offset);
                if (Framed.skippable(type)) {
                    // Skipped as it arrives, so a large skippable chunk is never buffered.
                    cursor += 4;
                    offset += 4;
                    skipping = size;
                    continue;
                }
                if (length - cursor - 4 < size) {
                    break;
                }
                final int count;
                try {
                    count = Framed.decode(crc, type, input, cursor + 4, size, scratch, 0, remaining(), offset);
                } catch (final Malformed error) {
                    throw error.kind() == Kind.LIMIT ? exceeded() : error;
                }
                if (count < 0) {
                    seen = true;
                } else if (count > 0) {
                    // The chunk becomes the output when that is empty, and the old output the next scratch.
                    scratch = adopt(scratch, count);
                    if (scratch.length < Framed.CHUNK) {
                        scratch = new byte[Framed.CHUNK];
                    }
                }
                cursor += 4 + size;
                offset += 4 + size;
                if (ready()) {
                    return;
                }
            }
            // A chunk before the identifier already failed, so a complete stream has seen one.
            if (end && (cursor < length || skipping > 0)) {
                throw Malformed.format("incomplete Snappy chunk at end of stream");
            }
        }
    }
}
