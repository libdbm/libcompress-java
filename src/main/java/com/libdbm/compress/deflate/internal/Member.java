package com.libdbm.compress.deflate.internal;

import static com.libdbm.compress.internal.Views.INT;

import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import com.libdbm.compress.Kind;
import com.libdbm.compress.internal.ArrayCompressor;
import com.libdbm.compress.internal.BlockDecompressor;
import com.libdbm.compress.internal.Bits;
import com.libdbm.compress.internal.Blocks;
import com.libdbm.compress.internal.Malformed;

/**
 * GZIP members (RFC 1952) around DEFLATE: the header with its optional fields, then the DEFLATE stream, then the CRC32
 * and ISIZE trailer. Concatenated members decode into one output.
 */
public final class Member {

    static final int FHCRC = 0x02;
    static final int FEXTRA = 0x04;
    static final int FNAME = 0x08;
    static final int FCOMMENT = 0x10;

    /** The zero-terminated fields, in the order they follow the header: the file name, then the comment. */
    private static final int[] FIELDS = {FNAME, FCOMMENT};

    private Member() {
    }

    /**
     * The header bytes for a member: method 8, the FNAME and FCOMMENT flags for the fields present, XFL 2 at level 9
     * and 4 at level 1, and OS 3 (Unix).
     *
     * @param level the compression level, which sets the XFL byte
     * @param mtime the modification time, 0 to 2^32 - 1
     * @param filename the original file name, or null
     * @param comment the comment, or null
     * @return the header
     */
    public static byte[] header(final int level, final long mtime, final String filename, final String comment) {
        final var name = filename == null ? null : filename.getBytes(StandardCharsets.UTF_8);
        final var note = comment == null ? null : comment.getBytes(StandardCharsets.UTF_8);
        final var header = new byte[10 + (name == null ? 0 : name.length + 1) + (note == null ? 0 : note.length + 1)];
        header[0] = 0x1F;
        header[1] = (byte) 0x8B;
        header[2] = 8;
        header[3] = (byte) ((name != null ? FNAME : 0) | (note != null ? FCOMMENT : 0));
        for (var i = 0; i < 4; i++) {
            header[4 + i] = (byte) (mtime >>> (8 * i));
        }
        header[8] = (byte) (level >= 9 ? 2 : level <= 1 ? 4 : 0);
        header[9] = 3;
        var at = 10;
        for (final var field : new byte[][] {name, note}) {
            if (field != null) {
                System.arraycopy(field, 0, header, at, field.length);
                at += field.length + 1;
            }
        }
        return header;
    }

    /**
     * The length of the member header at {@code data[offset, end)}, or -1 if it is incomplete.
     *
     * @param data the input
     * @param offset the first header byte
     * @param end the end of the available input
     * @return the header length, or -1 when more input is needed
     * @throws Malformed for an invalid header
     */
    public static int parse(final byte[] data, final int offset, final int end) {
        if (end - offset < 10) {
            return -1;
        }
        if ((data[offset] & 0xFF) != 0x1F || (data[offset + 1] & 0xFF) != 0x8B) {
            throw Malformed.format("Invalid GZIP magic number at position " + offset);
        }
        if (data[offset + 2] != 8) {
            throw Malformed.format("Unsupported compression method: " + (data[offset + 2] & 0xFF));
        }
        final var flags = data[offset + 3] & 0xFF;
        if ((flags & 0xE0) != 0) {
            throw Malformed.format("Reserved GZIP FLG bits set: 0x" + Integer.toHexString(flags));
        }
        var position = offset + 10;
        if ((flags & FEXTRA) != 0) {
            if (end - position < 2) {
                return -1;
            }
            final var extra = (data[position] & 0xFF) | (data[position + 1] & 0xFF) << 8;
            position += 2;
            if (end - position < extra) {
                return -1;
            }
            position += extra;
        }
        for (final var field : FIELDS) {
            if ((flags & field) != 0) {
                position = terminated(data, position, end);
                if (position < 0) {
                    return -1;
                }
            }
        }
        if ((flags & FHCRC) != 0) {
            if (end - position < 2) {
                return -1;
            }
            final var crc = new CRC32();
            crc.update(data, offset, position - offset);
            final var expected = (int) crc.getValue() & 0xFFFF;
            final var actual = (data[position] & 0xFF) | (data[position + 1] & 0xFF) << 8;
            if (actual != expected) {
                throw Malformed.format("Header CRC mismatch: expected 0x" + Integer.toHexString(expected) + ", got 0x"
                        + Integer.toHexString(actual));
            }
            position += 2;
        }
        return position - offset;
    }

    /** The position after the zero byte that ends the field at {@code position}, or -1 if it is not in the data. */
    private static int terminated(final byte[] data, final int position, final int end) {
        var index = position;
        while (index < end && data[index] != 0) {
            index++;
        }
        return index == end ? -1 : index + 1;
    }

    /**
     * Checks a member trailer against the decoded output.
     *
     * @param data the input
     * @param at the first trailer byte
     * @param crc the CRC32 of the decoded output
     * @param size the decoded length
     * @throws Malformed for a mismatch
     */
    public static void trailer(final byte[] data, final int at, final int crc, final long size) {
        final var expected = u32(data, at);
        if (expected != crc) {
            throw Malformed.format("CRC mismatch: expected 0x" + Integer.toHexString(expected) + ", got 0x"
                    + Integer.toHexString(crc));
        }
        final var length = u32(data, at + 4);
        if (length != (int) size) {
            throw Malformed.format("Size mismatch: expected " + Integer.toUnsignedLong(length) + ", got "
                    + (size & 0xFFFFFFFFL));
        }
    }

    /**
     * The little-endian 32-bit value at {@code data[at]}.
     *
     * @param data the bytes
     * @param at the first byte
     * @return the value
     */
    private static int u32(final byte[] data, final int at) {
        return (int) INT.get(data, at);
    }

    /**
     * The decoded size to start from: the last member's ISIZE, at most the 1032:1 DEFLATE expansion of the input.
     *
     * @param input the members
     * @return the hint
     */
    public static int hint(final byte[] input) {
        if (input.length < 4) {
            return 1024;
        }
        final var size = Integer.toUnsignedLong(u32(input, input.length - 4));
        return (int) Math.max(1024, Math.min(Math.min(size, input.length * 1032L), Blocks.MAX));
    }

    /**
     * The largest GZIP member for {@code length} input bytes and a header of {@code header} bytes.
     *
     * @param header the header length
     * @param length the input length
     * @return the bound
     */
    public static int bound(final int header, final int length) {
        final var bound = (long) header + Encoder.bound(length) + 8L;
        if (bound > Blocks.MAX) {
            throw new IllegalArgumentException("Input too large for one GZIP member array: " + length);
        }
        return (int) bound;
    }

    /** Writes one member. */
    public static final class Writer extends ArrayCompressor {

        private final Encoder encoder;
        private final Bits bits = new Bits();
        private final CRC32 crc = new CRC32();
        private final byte[] header;

        /**
         * A writer of members with this header.
         *
         * @param level the compression level, 1-9
         * @param mtime the modification time
         * @param filename the original file name, or null
         * @param comment the comment, or null
         */
        public Writer(final int level, final long mtime, final String filename, final String comment) {
            this.encoder = new Encoder(level);
            this.header = header(level, mtime, filename, comment);
        }

        @Override
        protected int room(final int length) {
            return bound(header.length, length);
        }

        @Override
        protected int encode(final byte[] input, final int offset, final int length, final byte[] output,
                final int position) {
            bits.clear();
            encoder.write(bits, input, offset, length);
            var op = position;
            System.arraycopy(header, 0, output, op, header.length);
            op += header.length;
            System.arraycopy(bits.bytes(), 0, output, op, bits.length());
            op += bits.length();
            crc.reset();
            crc.update(input, offset, length);
            final var value = (int) crc.getValue();
            for (var i = 0; i < 4; i++) {
                output[op + i] = (byte) (value >>> (8 * i));
                output[op + 4 + i] = (byte) (length >>> (8 * i));
            }
            return op + 8 - position;
        }
    }

    /** Reads concatenated members into one output, bounded cumulatively. */
    public static final class Reader extends BlockDecompressor {

        private final Inflater inflater = new Inflater(false);
        private final CRC32 crc = new CRC32();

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
            if (length < 10) {
                throw Malformed.format("Invalid GZIP header: too short");
            }
            final var end = offset + length;
            final var limit = position + capacity;
            var ip = offset;
            var op = position;
            while (ip < end) {
                if (end - ip < 10) {
                    throw Malformed.format("Incomplete GZIP member at position " + (ip - offset));
                }
                final var size = parse(input, ip, end);
                if (size < 0) {
                    throw Malformed.format("Truncated GZIP header at position " + (ip - offset));
                }
                ip += size;
                final int count;
                try {
                    count = inflater.inflate(input, ip, end, output, op, limit - op);
                } catch (final Malformed error) {
                    throw error.kind() == Kind.LIMIT ? Malformed.limit(capacity) : error;
                }
                ip += inflater.consumed();
                if (end - ip < 8) {
                    throw Malformed.format("Truncated GZIP trailer");
                }
                crc.reset();
                crc.update(output, op, count);
                trailer(input, ip, (int) crc.getValue(), count);
                op += count;
                ip += 8;
            }
            return op - position;
        }
    }
}
