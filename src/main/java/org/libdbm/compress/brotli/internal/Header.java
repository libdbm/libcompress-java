package org.libdbm.compress.brotli.internal;

import org.libdbm.compress.Kind;
import org.libdbm.compress.internal.Malformed;

/**
 * A meta-block header (RFC 7932 section 9.2), and the stream header before the first (section 9.1).
 *
 * @param type what follows the header
 * @param last whether this is the stream's last meta-block
 * @param length {@code MLEN} for a data meta-block, {@code MSKIPLEN} for metadata, 0 for the end
 */
record Header(Type type, boolean last, int length) {

    /** What follows a meta-block header. */
    enum Type {
        /** Nothing: the final, empty meta-block ({@code ISLAST} and {@code ISLASTEMPTY}). */
        END,

        /** Metadata, which the decoder skips. */
        METADATA,

        /** {@code MLEN} stored bytes. */
        STORED,

        /** {@code MLEN} bytes of prefix-coded commands. */
        COMPRESSED
    }

    /**
     * The bytes this meta-block adds to the output: {@code MLEN} for a stored or compressed one, 0 otherwise.
     *
     * @return the output size
     */
    int size() {
        return type == Type.STORED || type == Type.COMPRESSED ? length : 0;
    }

    /**
     * Reads the stream header and returns {@code WBITS}, 10 to 24; the window is {@code (1 << WBITS) - 16} bytes.
     *
     * @param reader the input
     * @return the window bits
     * @throws Malformed for the large-window extension, which is not supported
     */
    static int window(final BitReader reader) {
        if (reader.bit() == 0) {
            return 16;
        }
        final var high = reader.bits(3);
        if (high != 0) {
            return 17 + high;
        }
        final var low = reader.bits(3);
        if (low == 1) {
            throw new Malformed(Kind.UNSUPPORTED, "large-window Brotli streams are not supported");
        }
        return low == 0 ? 17 : 8 + low;
    }

    /**
     * Reads one meta-block header, up to the data. For metadata and stored meta-blocks the reader is left at the byte
     * boundary where the bytes begin, with the padding checked.
     *
     * @param reader the input
     * @return the header
     */
    static Header read(final BitReader reader) {
        final var last = reader.bit() == 1;
        if (last && reader.bit() == 1) {
            return new Header(Type.END, true, 0);
        }
        final var nibbles = reader.bits(2);
        if (nibbles == 3) {
            if (reader.bit() != 0) {
                throw Malformed.format("reserved metadata bit is set");
            }
            final var count = reader.bits(2);
            var length = 0;
            for (var i = 0; i < count; i++) {
                final var value = reader.bits(8);
                if (i == count - 1 && count > 1 && value == 0) {
                    throw Malformed.format("MSKIPLEN has a leading zero byte");
                }
                length |= value << (8 * i);
            }
            if (count > 0) {
                length++;
            }
            pad(reader);
            return new Header(Type.METADATA, last, length);
        }
        final var digits = nibbles + 4;
        var length = 0;
        for (var i = 0; i < digits; i++) {
            final var nibble = reader.bits(4);
            if (i == digits - 1 && digits > 4 && nibble == 0) {
                throw Malformed.format("MLEN has a leading zero nibble");
            }
            length |= nibble << (4 * i);
        }
        length++;
        if (!last && reader.bit() == 1) {
            pad(reader);
            return new Header(Type.STORED, false, length);
        }
        return new Header(Type.COMPRESSED, last, length);
    }

    /**
     * Skips to the byte boundary, whose padding bits must be zero.
     *
     * @param reader the input
     */
    static void pad(final BitReader reader) {
        if (reader.align() != 0) {
            throw Malformed.format("non-zero padding bits");
        }
    }
}
