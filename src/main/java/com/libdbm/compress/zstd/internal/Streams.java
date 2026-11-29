package com.libdbm.compress.zstd.internal;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import com.libdbm.compress.Kind;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.DecodingStream;
import com.libdbm.compress.internal.EncodingStream;
import com.libdbm.compress.internal.Malformed;
import com.libdbm.compress.internal.XXH64;

/**
 * Zstd streams. The writer emits one window-descriptor frame whose blocks are buffered to the full block size and
 * encoded with the window's earlier input as history, so the output does not depend on how writes are split. The
 * reader decodes a block at a time, keeping the frame's window of history.
 */
public final class Streams {

    private Streams() {
    }

    /** Writes one frame with a window of 1MB, or twice the block size if that is larger. */
    public static final class Writer extends EncodingStream {

        /**
         * The smallest window a stream declares: with the match tables kept across blocks, a 1MB reach keeps stream
         * output within 0.02% of a one-shot frame's on the corpus.
         */
        private static final int WINDOW = 1 << 20;

        private final int block;
        private final boolean checksum;
        private final BlockWriter writer;
        private final XXH64 digest = new XXH64(0);
        private final byte[] head = new byte[3];
        private final int exponent;
        private final int window;
        private final byte[] buffer;
        private int history;
        private int length;

        /**
         * A writer to {@code sink}.
         *
         * @param sink where the frame goes
         * @param level the compression level, 1-22
         * @param block the block size, 1 to 128KB
         * @param checksum whether to write the content checksum
         * @param validate whether each compressed block is decoded and compared before it is used
         * @param strict whether an encoding failure throws instead of falling back to a raw block
         */
        public Writer(final OutputStream sink, final int level, final int block, final boolean checksum,
                final boolean validate, final boolean strict) {
            super(sink);
            this.block = block;
            this.checksum = checksum;
            this.writer = new BlockWriter(FrameWriter.depth(level), level >= 6 ? 3 : 4, FrameWriter.nice(level),
                    FrameWriter.strength(level), level <= 3, FrameWriter.chain(level), validate, strict);
            var exponent = 0;
            while ((1L << (10 + exponent)) < Math.max(2L * block, WINDOW)) {
                exponent++;
            }
            this.exponent = exponent;
            this.window = 1 << (10 + exponent);
            // The window's history and four blocks: the buffer slides once every four blocks.
            this.buffer = new byte[window + 4 * block];
        }

        @Override
        protected void header() throws IOException {
            final var header = new byte[6];
            for (var i = 0; i < 4; i++) {
                header[i] = (byte) (Frame.MAGIC >>> (8 * i));
            }
            header[4] = (byte) (checksum ? 0x04 : 0x00);
            header[5] = (byte) (exponent << 3);
            sink.write(header);
            writer.stream(buffer, window);
        }

        @Override
        protected void encode(final byte[] bytes, final int offset, final int count) throws IOException {
            if (checksum) {
                digest.update(bytes, offset, count);
            }
            var position = offset;
            final var end = offset + count;
            while (position < end) {
                final var size = Math.min(history + block - length, end - position);
                System.arraycopy(bytes, position, buffer, length, size);
                length += size;
                position += size;
                if (length - history == block) {
                    emit(false);
                }
            }
        }

        @Override
        protected void finish() throws IOException {
            if (length > history) {
                emit(true);
            } else {
                FrameWriter.header(head, 0, true, 0, 0);
                sink.write(head);
            }
            if (checksum) {
                final var value = (int) digest.digest();
                sink.write(new byte[] {(byte) value, (byte) (value >>> 8), (byte) (value >>> 16),
                    (byte) (value >>> 24)});
            }
        }

        private void emit(final boolean last) throws IOException {
            final var size = length - history;
            if (FrameWriter.repeated(buffer, history, size)) {
                // One repeated byte, written RLE without searching, as the frame writer does.
                FrameWriter.header(head, 0, last, 1, size);
                sink.write(head);
                sink.write(buffer[history]);
            } else {
                final var compressed = writer.encode(buffer, 0, history, length);
                if (compressed > 0 && compressed < size) {
                    FrameWriter.header(head, 0, last, 2, compressed);
                    sink.write(head);
                    sink.write(writer.bytes(), 0, compressed);
                } else {
                    writer.discard();
                    FrameWriter.header(head, 0, last, 0, size);
                    sink.write(head);
                    sink.write(buffer, history, size);
                }
            }
            history = length;
            if (buffer.length - length < block) {
                // Keeps the window's history at the front; the match tables move with it.
                final var shift = length - window;
                System.arraycopy(buffer, shift, buffer, 0, window);
                writer.slide(shift);
                history -= shift;
                length -= shift;
            }
        }
    }

    /** Decodes concatenated frames incrementally, bounded by the limit across all of them. */
    public static final class Reader extends DecodingStream {

        private final boolean verified;
        private final long widest;
        private final Literals literals = new Literals();
        private final Sequences sequences = new Sequences();
        private Frame.Header header;
        private boolean ended;
        private long skipping;
        private long count;
        private long keep;
        private long window;
        private XXH64 digest;
        private byte[] history = new byte[0];
        private int filled;

        /**
         * A reader of {@code source}.
         *
         * @param source the compressed frames
         * @param limit the cumulative output limit
         * @param buffer the most compressed bytes buffered
         * @param verified whether each frame's output is held until its checksum and size validate
         * @param widest the largest accepted frame window size
         */
        public Reader(final InputStream source, final long limit, final long buffer, final boolean verified,
                final long widest) {
            super(source, limit, buffer);
            this.verified = verified;
            this.widest = widest;
        }

        @Override
        protected String name() {
            return "Zstd";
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
                throw Malformed.format("incomplete Zstd frame at end of stream");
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
            final var effective = parsed.window() >= 0 ? parsed.window() : parsed.size();
            if (effective > widest) {
                throw Malformed.window(effective, widest);
            }
            header = parsed;
            ended = false;
            count = 0;
            digest = parsed.checksum() ? new XXH64(0) : null;
            window = effective;
            // History kept for matches: the window, but never more than the output still allowed.
            keep = Math.min(window, remaining());
            filled = 0;
            literals.reset();
            sequences.reset();
            return true;
        }

        private boolean block() {
            if (length - cursor < 3) {
                return false;
            }
            final var field = (input[cursor] & 0xFF) | (input[cursor + 1] & 0xFF) << 8
                    | (input[cursor + 2] & 0xFF) << 16;
            final var last = (field & 1) != 0;
            final var type = (field >> 1) & 3;
            final var size = field >>> 3;
            final var block = header.block();
            if (size > block) {
                throw Malformed.format("block size " + size + " exceeds maximum " + block + " bytes");
            }
            if (type == 3) {
                throw Malformed.format("reserved block type encountered");
            }
            final var body = type == 1 ? 1 : size;
            if (length - cursor - 3 < body) {
                return false;
            }
            final var at = cursor + 3;
            room(block);
            final var budget = remaining();
            final var start = filled;
            final var limit = filled + (int) Math.min(history.length - filled, budget);
            switch (type) {
                case 0 -> {
                    if (size > limit - filled) {
                        throw exceeded();
                    }
                    System.arraycopy(input, at, history, filled, size);
                    filled += size;
                }
                case 1 -> {
                    if (size > limit - filled) {
                        throw exceeded();
                    }
                    Arrays.fill(history, filled, filled + size, input[at]);
                    filled += size;
                }
                default -> {
                    try {
                        final var after = literals.decode(input, at, at + size);
                        filled = sequences.execute(input, after, at + size, literals, history, 0, filled,
                                filled + block, limit, window);
                    } catch (final Malformed error) {
                        throw error.kind() == Kind.LIMIT ? exceeded() : error;
                    }
                }
            }
            output(history, start, filled - start);
            cursor = at + body;
            ended = last;
            return true;
        }

        /** Makes room for a block after the history, compacting only once the buffer exceeds twice the window. */
        private void room(final int block) {
            if (history.length - filled < block) {
                final var kept = Math.min(keep, (long) Blocks.MAX - block);
                final var ceiling = Math.min(kept * 2L + block, Blocks.MAX);
                final var need = (long) filled + block;
                if (need <= ceiling) {
                    history = Arrays.copyOf(history, (int) Math.min(Math.max(history.length * 2L, need), ceiling));
                } else {
                    final var retained = (int) Math.min(filled, kept);
                    final var drop = filled - retained;
                    if (drop > 0) {
                        System.arraycopy(history, drop, history, 0, retained);
                        filled = retained;
                    }
                    if (history.length - filled < block) {
                        history = Arrays.copyOf(history, (int) Math.min((long) filled + block, Blocks.MAX));
                    }
                }
            }
        }

        private boolean seal() {
            if (digest != null) {
                if (length - cursor < 4) {
                    return false;
                }
                final var expected = (input[cursor] & 0xFF) | (input[cursor + 1] & 0xFF) << 8
                        | (input[cursor + 2] & 0xFF) << 16 | (input[cursor + 3] & 0xFF) << 24;
                final var actual = (int) digest.digest();
                if (expected != actual) {
                    throw Malformed.format("content checksum mismatch: expected=0x" + Integer.toHexString(expected)
                            + ", actual=0x" + Integer.toHexString(actual));
                }
                cursor += 4;
            }
            if (header.size() >= 0 && count != header.size()) {
                throw Malformed.format("content size mismatch: expected " + header.size() + ", got " + count);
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
