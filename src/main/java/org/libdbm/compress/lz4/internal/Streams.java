package org.libdbm.compress.lz4.internal;

import static org.libdbm.compress.internal.Views.INT;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import org.libdbm.compress.Kind;
import org.libdbm.compress.internal.DecodingStream;
import org.libdbm.compress.internal.EncodingStream;
import org.libdbm.compress.internal.Malformed;
import org.libdbm.compress.internal.XXH32;

/**
 * LZ4 frame streams. The encoder writes one frame of linked blocks, so matches span writes; the decoder emits a block
 * at a time, keeping a 64KB window for linked blocks.
 */
public final class Streams {

    private static final int WINDOW = 0xFFFF;

    /**
     * The most output one byte of a block can produce: a length byte of 255 adds 255 bytes to a match, and no other
     * byte adds more.
     */
    private static final int EXPANSION = 255;

    private Streams() {
    }

    /** Buffers input into blocks of the frame's block size and compresses each, linked to the 64KB before it. */
    public static final class Writer extends EncodingStream {

        private final int level;
        private final boolean checksum;
        private final int block;
        private final XXH32 digest;
        private final Linked linked;
        private final High high;
        private byte[] buffer = new byte[0];
        private byte[] scratch = new byte[0];
        private int start;
        private int length;

        /**
         * A writer to {@code sink}.
         *
         * @param sink where the frame goes
         * @param level the compression level, 1-9
         * @param checksum whether to write a content checksum
         * @param block the block size
         */
        public Writer(final OutputStream sink, final int level, final boolean checksum, final int block) {
            super(sink);
            this.level = level;
            this.checksum = checksum;
            this.block = block;
            this.digest = checksum ? new XXH32(0) : null;
            this.linked = level == 1 ? new Linked() : null;
            this.high = level >= 2 ? new High() : null;
        }

        @Override
        protected void header() throws IOException {
            final var header = new byte[7];
            INT.set(header, 0, Frame.MAGIC);
            header[4] = (byte) (0x40 | (checksum ? 0x04 : 0));
            header[5] = (byte) (Frame.code(block) << 4);
            header[6] = (byte) Frame.check(header, 4, 2);
            sink.write(header);
        }

        @Override
        protected void encode(final byte[] bytes, final int offset, final int count) throws IOException {
            if (digest != null) {
                digest.update(bytes, offset, count);
            }
            var position = offset;
            final var end = offset + count;
            while (position < end) {
                final var size = Math.min(block - (length - start), end - position);
                reserve(length + size);
                System.arraycopy(bytes, position, buffer, length, size);
                length += size;
                position += size;
                if (length - start == block) {
                    emit();
                }
            }
        }

        @Override
        protected void finish() throws IOException {
            if (length > start) {
                emit();
            }
            final var trailer = new byte[8];
            if (digest != null) {
                INT.set(trailer, 4, digest.digest());
            }
            sink.write(trailer, 0, checksum ? 8 : 4);
        }

        private void reserve(final int size) {
            if (size <= buffer.length) {
                return;
            }
            final var capacity = Math.min(Math.max(Math.max(buffer.length * 2, 1024), size), WINDOW + block);
            buffer = Arrays.copyOf(buffer, capacity);
        }

        /** Compresses the pending input as one block, then keeps its last 64KB as the window. */
        private void emit() throws IOException {
            final var size = length - start;
            final var room = 4 + Encoder.bound(size);
            if (scratch.length < room) {
                scratch = new byte[room];
            }
            final var count = high != null ? high.encode(buffer, 0, start, length, scratch, 4, level)
                    : linked.encode(buffer, start, length, scratch, 4);
            if (count < size) {
                INT.set(scratch, 0, count);
                sink.write(scratch, 0, 4 + count);
            } else {
                INT.set(scratch, 0, size | 0x80000000);
                sink.write(scratch, 0, 4);
                sink.write(buffer, start, size);
            }
            final var keep = Math.min(length, WINDOW);
            if (linked != null) {
                linked.slide(length - keep);
            }
            System.arraycopy(buffer, length - keep, buffer, 0, keep);
            start = keep;
            length = keep;
        }
    }

    /** Decodes concatenated frames incrementally, bounded by the limit across all of them. */
    public static final class Reader extends DecodingStream {

        private final boolean verified;
        private final Decoder decoder = new Decoder(Long.MAX_VALUE);
        private Frame.Header header;
        private boolean ended;
        private long skipping;
        private long count;
        private XXH32 digest;
        private byte[] window = new byte[0];
        private int filled;

        /**
         * A reader of {@code source}.
         *
         * @param source the compressed frames
         * @param limit the cumulative output limit
         * @param buffer the most compressed bytes buffered
         * @param verified whether each frame's output is held until its checksum and size validate
         */
        public Reader(final InputStream source, final long limit, final long buffer, final boolean verified) {
            super(source, limit, buffer);
            this.verified = verified;
        }

        @Override
        protected String name() {
            return "LZ4";
        }

        @Override
        protected void decode(final boolean end) {
            var progressed = true;
            while (progressed && !ready()) {
                if (skipping > 0) {
                    final var size = (int) Math.min(length - cursor, skipping);
                    cursor += size;
                    skipping -= size;
                    progressed = size > 0;
                } else if (header == null) {
                    progressed = cursor < length && start();
                } else if (ended) {
                    progressed = seal();
                } else {
                    progressed = block();
                }
            }
            if (end && !ready() && (header != null || skipping > 0 || cursor < length)) {
                throw Malformed.format("incomplete LZ4 frame at end of stream");
            }
        }

        private boolean start() {
            final var parsed = Frame.header(input, cursor, length);
            if (parsed == null) {
                return false;
            }
            cursor += parsed.length();
            if (parsed.skip() >= 0) {
                skipping = parsed.skip();
                return true;
            }
            if (parsed.size() >= 0 && parsed.size() > remaining()) {
                throw exceeded();
            }
            header = parsed;
            ended = false;
            count = 0;
            digest = parsed.content() ? new XXH32(0) : null;
            filled = 0;
            return true;
        }

        private boolean block() {
            if (length - cursor < 4) {
                return false;
            }
            final var field = (int) INT.get(input, cursor);
            if (field == 0) {
                cursor += 4;
                ended = true;
                return true;
            }
            final var size = field & 0x7FFFFFFF;
            if (size > header.block()) {
                throw Malformed.format("block size " + size + " exceeds maximum " + header.block());
            }
            final var trailer = header.blocks() ? 4 : 0;
            if (length - cursor < 4L + size + trailer) {
                return false;
            }
            final var at = cursor + 4;
            if (header.blocks() && (int) INT.get(input, at + size) != XXH32.hash(input, at, size, 0)) {
                throw Malformed.format("block checksum mismatch");
            }
            final var budget = remaining();
            final var uncompressed = (field & 0x80000000) != 0;
            if (uncompressed && size > budget) {
                throw exceeded();
            }
            // A block decodes to at most EXPANSION times its size plus a token's worth, so a small block needs no
            // window of the frame's whole block size.
            final var room = uncompressed ? size
                    : (int) Math.min(Math.min(header.block(), budget), (long) size * EXPANSION + 64);
            if (header.independent()) {
                filled = 0;
                if (room > window.length) {
                    window = new byte[room];
                }
            } else if (filled + room > window.length) {
                final var keep = Math.min(filled, WINDOW + 1);
                if (keep + room > window.length) {
                    final var grown = new byte[keep + room];
                    if (keep > 0) {
                        System.arraycopy(window, filled - keep, grown, 0, keep);
                    }
                    window = grown;
                } else if (keep > 0) {
                    System.arraycopy(window, filled - keep, window, 0, keep);
                }
                filled = keep;
            }
            final int produced;
            if (uncompressed) {
                System.arraycopy(input, at, window, filled, size);
                produced = size;
            } else {
                try {
                    produced = decoder.block(input, at, size, window, header.independent() ? filled : 0, filled,
                            room);
                } catch (final Malformed error) {
                    if (error.kind() == Kind.LIMIT) {
                        throw header.block() <= budget
                                ? Malformed.format("block decodes past the maximum block size " + header.block())
                                : exceeded();
                    }
                    throw error;
                }
            }
            output(window, filled, produced);
            filled += produced;
            cursor = at + size + trailer;
            return true;
        }

        private boolean seal() {
            if (digest != null) {
                if (length - cursor < 4) {
                    return false;
                }
                if ((int) INT.get(input, cursor) != digest.digest()) {
                    throw Malformed.format("content checksum mismatch");
                }
                cursor += 4;
            }
            if (header.size() >= 0 && count != header.size()) {
                throw Malformed.format("decompressed size " + count + " != expected " + header.size());
            }
            release();
            header = null;
            return true;
        }

        private void output(final byte[] bytes, final int offset, final int size) {
            if (digest != null) {
                digest.update(bytes, offset, size);
            }
            count += size;
            if (verified) {
                hold(bytes, offset, size);
            } else {
                emit(bytes, offset, size);
            }
        }
    }
}
