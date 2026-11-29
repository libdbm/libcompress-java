package org.libdbm.compress.snappy.internal;

import static org.libdbm.compress.internal.Views.INT;

import java.util.zip.CRC32C;
import org.libdbm.compress.Kind;
import org.libdbm.compress.internal.ArrayCompressor;
import org.libdbm.compress.internal.BlockDecompressor;
import org.libdbm.compress.internal.Blocks;
import org.libdbm.compress.internal.Malformed;
import org.libdbm.compress.internal.Varint;
import org.libdbm.compress.snappy.SnappyOptions;

/**
 * The Snappy framing format, as {@code snzip} reads and writes it: a stream identifier, then chunks of a type byte, a
 * 3-byte length and a masked CRC32C of the uncompressed data.
 */
public final class Framed {

    /** The stream identifier chunk: type 0xFF, length 6, {@code "sNaPpY"}. */
    private static final byte[] IDENTIFIER = {(byte) 0xFF, 6, 0, 0, 's', 'N', 'a', 'P', 'p', 'Y'};

    /**
     * A copy of the stream identifier chunk, for a caller that hands it to code it does not control.
     *
     * @return the identifier's 10 bytes
     */
    static byte[] identifier() {
        return IDENTIFIER.clone();
    }

    /** The most uncompressed bytes a chunk may hold. */
    public static final int CHUNK = SnappyOptions.MAX_CHUNK;

    /**
     * The longest body a compressed chunk can have: the checksum, a 5-byte length, and at most 6 bytes per output
     * byte (a 1-byte literal with a 4-byte length) for {@link #CHUNK} bytes.
     */
    static final long BODY = 4 + 5 + 6L * CHUNK;

    private Framed() {
    }

    /** The masked CRC32C of {@code data[offset, offset + length)}, as the framing format stores it. */
    static int checksum(final CRC32C crc, final byte[] data, final int offset, final int length) {
        crc.reset();
        crc.update(data, offset, length);
        final var value = (int) crc.getValue();
        return ((value >>> 15) | (value << 17)) + 0xA282EAD8;
    }

    /**
     * The largest framed output for {@code length} input bytes in chunks of {@code chunk} bytes.
     *
     * @param length the input length
     * @param chunk the chunk size
     * @return the bound
     */
    public static int bound(final int length, final int chunk) {
        final var chunks = Math.max(1, (length + (long) chunk - 1) / chunk);
        final var bound = IDENTIFIER.length + (long) length + length / 60 + chunks * (8 + 26);
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("input too large for one framed Snappy array: " + length);
        }
        return (int) bound;
    }

    /**
     * Writes one chunk of {@code input[offset, offset + length)} at {@code output[position]}: compressed when that is
     * smaller, stored otherwise.
     *
     * @param encoder the raw block encoder
     * @param input the source
     * @param offset the first byte of the chunk
     * @param length the chunk's length, 1 to {@link #CHUNK}
     * @param output the destination, with room for the chunk header and a raw block
     * @param position the first byte written
     * @return the number of bytes written
     */
    static int chunk(final Encoder encoder, final CRC32C crc, final byte[] input, final int offset, final int length,
            final byte[] output, final int position) {
        final var checksum = checksum(crc, input, offset, length);
        final var count = encoder.encode(input, offset, length, output, position + 8);
        final int type;
        final int size;
        if (count < length) {
            type = 0x00;
            size = count;
        } else {
            type = 0x01;
            size = length;
            System.arraycopy(input, offset, output, position + 8, length);
        }
        INT.set(output, position, type | (size + 4) << 8);
        INT.set(output, position + 4, checksum);
        return 8 + size;
    }

    /**
     * Checks a chunk header before its body is read: rejects an unskippable reserved type, and a size no valid chunk
     * of {@code type} can have.
     *
     * @param type the chunk type
     * @param length the body length
     * @param at the chunk's offset in the stream, for messages
     * @throws Malformed for an invalid header
     */
    static void header(final int type, final int length, final long at) {
        switch (type) {
            case 0xFF -> {
                if (length != 6) {
                    throw Malformed.format("invalid stream identifier length: " + length);
                }
            }
            case 0x00 -> {
                if (length > BODY) {
                    throw Malformed.format("compressed chunk size " + length + " exceeds maximum " + BODY);
                }
            }
            case 0x01 -> {
                if (length - 4 > CHUNK) {
                    throw Malformed.format("uncompressed chunk size " + (length - 4) + " exceeds maximum " + CHUNK);
                }
            }
            default -> {
                if (type >= 0x02 && type <= 0x7F) {
                    throw Malformed.format("unsupported unskippable chunk type: 0x" + Integer.toHexString(type)
                            + " at offset " + at);
                }
            }
        }
    }

    /**
     * Whether a chunk of {@code type} is skipped: padding (0xFE) and the reserved skippable types (0x80-0xFD).
     *
     * @param type the chunk type
     * @return whether its body is ignored
     */
    static boolean skippable(final int type) {
        return type >= 0x80 && type <= 0xFE;
    }

    /**
     * Decodes the chunk of {@code type} whose body is {@code input[offset, offset + length)}, writing at most
     * {@code room} bytes at {@code output[position]}.
     *
     * @param type the chunk type
     * @param input the source
     * @param offset the first body byte, after the 4-byte chunk header
     * @param length the body length
     * @param output the destination
     * @param position the first byte written
     * @param room the most bytes this chunk may produce under the limit
     * @param at the chunk's offset in the stream, for messages
     * @return the number of bytes written, or -1 for the stream identifier
     */
    static int decode(final CRC32C crc, final int type, final byte[] input, final int offset, final int length,
            final byte[] output, final int position, final long room, final long at) {
        header(type, length, at);
        switch (type) {
            case 0xFF -> {
                for (var i = 0; i < 6; i++) {
                    if (input[offset + i] != IDENTIFIER[4 + i]) {
                        throw Malformed.format("invalid stream identifier content");
                    }
                }
                return -1;
            }
            case 0x00 -> {
                if (length < 4) {
                    throw Malformed.format("compressed chunk too small for checksum");
                }
                final var declared = Varint.value(Varint.read(input, offset + 4, offset + length, 5));
                if (declared > CHUNK) {
                    throw Malformed.format("compressed chunk decodes to more than " + CHUNK + " bytes");
                }
                // The declared length is within the chunk's 64KB, so a LIMIT failure is the configured cap.
                final var count = Decoder.block(input, offset + 4, offset + length, output, position,
                        (int) Math.min(CHUNK, room));
                verify(crc, (int) INT.get(input, offset), output, position, count, "compressed");
                return count;
            }
            case 0x01 -> {
                if (length < 4) {
                    throw Malformed.format("uncompressed chunk too small for checksum");
                }
                final var size = length - 4;
                if (size > room) {
                    throw Malformed.limit(room);
                }
                verify(crc, (int) INT.get(input, offset), input, offset + 4, size, "uncompressed");
                System.arraycopy(input, offset + 4, output, position, size);
                return size;
            }
            default -> {
                // Padding (0xFE) and reserved skippable chunks (0x80-0xFD) are ignored.
                return 0;
            }
        }
    }

    private static void verify(final CRC32C crc, final int expected, final byte[] data, final int offset,
            final int length, final String kind) {
        final var actual = checksum(crc, data, offset, length);
        if (expected != actual) {
            throw Malformed.format("checksum mismatch for " + kind + " chunk: expected 0x"
                    + Integer.toHexString(expected) + ", got 0x" + Integer.toHexString(actual));
        }
    }

    /** Writes the stream identifier, then chunks of at most {@code chunk} bytes. */
    public static final class Writer extends ArrayCompressor {

        private final Encoder encoder = new Encoder();
        private final CRC32C crc = new CRC32C();
        private final int chunk;

        /**
         * A writer of {@code chunk}-byte chunks.
         *
         * @param chunk the chunk size, 1 to {@link #CHUNK}
         */
        public Writer(final int chunk) {
            this.chunk = chunk;
        }

        @Override
        protected int room(final int length) {
            return bound(length, chunk);
        }

        @Override
        protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position) {
            System.arraycopy(IDENTIFIER, 0, output, position, IDENTIFIER.length);
            var op = position + IDENTIFIER.length;
            final var end = offset + length;
            for (var at = offset; at < end; ) {
                final var size = Math.min(chunk, end - at);
                op += chunk(encoder, crc, input, at, size, output, op);
                at += size;
            }
            return op - position;
        }
    }

    /** Reads a framed stream, or several concatenated, into one output, bounded cumulatively. */
    public static final class Reader extends BlockDecompressor {

        private final CRC32C crc = new CRC32C();

        /**
         * A reader whose output never exceeds {@code limit} bytes.
         *
         * @param limit the decode limit
         */
        public Reader(final long limit) {
            super(limit);
        }

        @Override
        protected int decode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position, final int capacity) {
            if (length == 0) {
                throw Malformed.format("cannot decompress empty stream");
            }
            final var end = offset + length;
            final var limit = position + capacity;
            var seen = false;
            var ip = offset;
            var op = position;
            while (ip < end) {
                if (end - ip < 4) {
                    throw Malformed.format("incomplete chunk header at offset " + (ip - offset));
                }
                final var type = input[ip] & 0xFF;
                final var size = (int) INT.get(input, ip) >>> 8;
                if (size > end - ip - 4) {
                    throw Malformed.format("chunk length " + size + " at offset " + (ip - offset)
                            + " exceeds data bounds");
                }
                if (!seen && type != 0xFF) {
                    throw Malformed.format("chunk type 0x" + Integer.toHexString(type) + " at offset "
                            + (ip - offset) + " before stream identifier");
                }
                final int count;
                try {
                    count = Framed.decode(crc, type, input, ip + 4, size, output, op, limit - op, ip - offset);
                } catch (final Malformed error) {
                    throw error.kind() == Kind.LIMIT ? Malformed.limit(capacity) : error;
                }
                if (count < 0) {
                    seen = true;
                } else {
                    op += count;
                }
                ip += 4 + size;
            }
            // The first chunk is the identifier, or the loop has thrown: seen is true here.
            return op - position;
        }
    }
}
