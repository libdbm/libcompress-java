package org.libdbm.compress.brotli.internal;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.libdbm.compress.internal.Malformed;

/**
 * The Brotli static dictionary (RFC 7932 Appendix A) and its word transforms (section 8, Appendix B). The 122,784
 * dictionary bytes are the module resource {@code dictionary.bin}, read once on first use and checked against their
 * length and SHA-256.
 */
final class Dictionary {

    /** The number of dictionary bytes. */
    static final int SIZE = 122_784;

    /** The bit depth of the number of words of each length (NDBITS). */
    static final int[] BITS = {0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5};

    /** The offset of the first word of each length (DOFFSET). */
    static final int[] OFFSETS = offsets();

    /** The number of word transforms. */
    static final int TRANSFORMS = 121;

    private static final String DIGEST = "20e42eb1b511c21806d4d227d07e5dd06877d8ce7b3a817f378f313653f35c70";

    private Dictionary() {
    }

    /** Holds the bytes, so they are read only when a stream first refers to the dictionary. */
    private static final class Holder {

        static final byte[] BYTES = load();
    }

    /**
     * The dictionary bytes. Callers must not change them.
     *
     * @return the 122,784 bytes
     */
    static byte[] bytes() {
        return Holder.BYTES;
    }

    /**
     * Writes word {@code id} of {@code length} bytes, transformed, at {@code position} (section 8).
     *
     * @param output the destination
     * @param position the first byte written
     * @param length the word length, 4-24
     * @param id the word index within its length and the transform, as the distance gives it
     * @param room the most bytes that may be written
     * @return the bytes written
     * @throws Malformed for an invalid length or transform, or a word longer than {@code room}
     */
    static int word(final byte[] output, final int position, final int length, final int id, final int room) {
        if (length < 4 || length > 24) {
            throw Malformed.format("invalid dictionary word length");
        }
        final var bits = BITS[length];
        final var transform = id >> bits;
        if (transform >= TRANSFORMS) {
            throw Malformed.format("invalid dictionary transform");
        }
        var start = OFFSETS[length] + (id & ((1 << bits) - 1)) * length;
        var end = start + length;
        final var type = Tables.TYPES[transform];
        if (type >= 12) {
            end = Math.max(start, end - (type - 11));
        } else if (type >= 3) {
            start = Math.min(end, start + type - 2);
        }
        final var prefix = Tables.PREFIXES[transform];
        final var suffix = Tables.SUFFIXES[transform];
        final var total = prefix.length + (end - start) + suffix.length;
        if (total > room) {
            throw Malformed.format("dictionary word exceeds the meta-block length");
        }
        var at = position;
        for (final var value : prefix) {
            output[at++] = value;
        }
        final var word = at;
        System.arraycopy(bytes(), start, output, at, end - start);
        at += end - start;
        if (type == 1) {
            upper(output, word, at);
        } else if (type == 2) {
            var i = word;
            while (i < at) {
                i += upper(output, i, at);
            }
        }
        for (final var value : suffix) {
            output[at++] = value;
        }
        return total;
    }

    /**
     * Uppercases the character at {@code position} in {@code output[position, end)}, which is not empty, as section 8
     * defines it, and returns its length in bytes.
     */
    private static int upper(final byte[] output, final int position, final int end) {
        final var value = output[position] & 0xFF;
        if (value < 192) {
            if (value >= 'a' && value <= 'z') {
                output[position] ^= 32;
            }
            return 1;
        }
        if (value < 224) {
            if (position + 1 < end) {
                output[position + 1] ^= 32;
            }
            return 2;
        }
        if (position + 2 < end) {
            output[position + 2] ^= 5;
        }
        return 3;
    }

    private static int[] offsets() {
        final var offsets = new int[25];
        for (var length = 4; length < 24; length++) {
            offsets[length + 1] = offsets[length] + length * (1 << BITS[length]);
        }
        return offsets;
    }

    private static byte[] load() {
        try (var input = Dictionary.class.getResourceAsStream("dictionary.bin")) {
            if (input == null) {
                throw new IllegalStateException("the Brotli dictionary resource is missing");
            }
            final var bytes = input.readAllBytes();
            final var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (bytes.length != SIZE || !digest.equals(DIGEST)) {
                throw new IllegalStateException("the Brotli dictionary resource is corrupt: " + bytes.length
                        + " bytes, SHA-256 " + digest);
            }
            return bytes;
        } catch (final IOException error) {
            throw new UncheckedIOException("the Brotli dictionary resource cannot be read", error);
        } catch (final NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is not available", error);
        }
    }
}
