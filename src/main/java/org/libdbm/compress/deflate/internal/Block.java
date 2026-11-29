package org.libdbm.compress.deflate.internal;

import java.util.Arrays;
import org.libdbm.compress.internal.Bits;
import org.libdbm.compress.internal.Lengths;

/**
 * Writes one DEFLATE block of packed tokens as stored, fixed or dynamic, whichever has the smallest estimated size in
 * bytes; a tie goes to stored, then fixed.
 */
final class Block {

    private static final int[] ORDER = {16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15};
    private static final int[] LENGTH_BASE = {3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51,
        59, 67, 83, 99, 115, 131, 163, 195, 227, 258};
    private static final int[] LENGTH_EXTRA = {0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4,
        4, 5, 5, 5, 5, 0};
    private static final int[] DISTANCE_BASE = {1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385,
        513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577};
    private static final int[] DISTANCE_EXTRA = {0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9,
        10, 10, 11, 11, 12, 12, 13, 13};
    private static final int[] LENGTH_CODE = new int[259];
    private static final byte[] DISTANCE_SMALL = new byte[257];
    private static final byte[] DISTANCE_LARGE = new byte[256];
    private static final int[] FIXED_LITERALS = new int[288];
    private static final int[] FIXED_DISTANCES = new int[30];
    private static final int[] FIXED_LITERAL_CODES;
    private static final int[] FIXED_DISTANCE_CODES;

    static {
        for (var length = 3; length <= 258; length++) {
            var code = 285;
            if (length < 11) {
                code = 257 + length - 3;
            } else if (length < 258) {
                for (var c = 0; c < LENGTH_BASE.length - 1; c++) {
                    if (length < LENGTH_BASE[c + 1]) {
                        code = 257 + c;
                        break;
                    }
                }
            }
            LENGTH_CODE[length] = code;
        }
        for (var distance = 1; distance <= 32768; distance++) {
            var code = 29;
            if (distance <= 4) {
                code = distance - 1;
            } else {
                for (var c = 4; c < 29; c++) {
                    if (distance < DISTANCE_BASE[c + 1]) {
                        code = c;
                        break;
                    }
                }
            }
            if (distance <= 256) {
                DISTANCE_SMALL[distance] = (byte) code;
            } else {
                DISTANCE_LARGE[(distance - 1) >>> 7] = (byte) code;
            }
        }
        for (var i = 0; i < 288; i++) {
            FIXED_LITERALS[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
        }
        Arrays.fill(FIXED_DISTANCES, 5);
        FIXED_LITERAL_CODES = codes(FIXED_LITERALS, new int[288], new int[16], new int[16]);
        FIXED_DISTANCE_CODES = codes(FIXED_DISTANCES, new int[30], new int[16], new int[16]);
    }

    private final int[] literals = new int[286];
    private final int[] distances = new int[30];
    private final int[] combined = new int[286 + 30];
    private final int[] symbols = new int[286 + 30];
    private final int[] widths = new int[286 + 30];
    private final int[] values = new int[286 + 30];
    // Per-block scratch, reused so that a block allocates nothing.
    private final Lengths builder = new Lengths();
    private final int[] single = new int[30];
    private final int[] alphabet = new int[19];
    private final int[] literalLengths = new int[286];
    private final int[] distanceLengths = new int[30];
    private final int[] alphabetLengths = new int[19];
    private final int[] literalCodes = new int[286];
    private final int[] distanceCodes = new int[30];
    private final int[] alphabetCodes = new int[19];
    private final int[] counts = new int[16];
    private final int[] next = new int[16];
    private int extra;
    private int runs;

    /**
     * Writes the block of {@code tokens[0, count)}, which encode {@code raw[offset, offset + size)}.
     *
     * @param bits the destination
     * @param tokens the packed tokens
     * @param count the number of tokens
     * @param raw the input the tokens encode
     * @param offset the first input byte of the block
     * @param size the block's input length
     * @param last whether this is the final block
     */
    void block(final Bits bits, final int[] tokens, final int count, final byte[] raw, final int offset,
            final int size, final boolean last) {
        tally(tokens, count);
        var used = false;
        for (final var frequency : distances) {
            used |= frequency != 0;
        }
        final int[] frequencies;
        if (used) {
            frequencies = distances;
        } else {
            // A block with no matches still describes one distance code.
            frequencies = single;
            frequencies[0] = 1;
        }
        builder.limited(literals, 286, 15, literalLengths);
        builder.limited(frequencies, 30, 15, distanceLengths);
        var hlit = 286;
        while (hlit > 257 && literalLengths[hlit - 1] == 0) {
            hlit--;
        }
        var hdist = 30;
        while (hdist > 1 && distanceLengths[hdist - 1] == 0) {
            hdist--;
        }
        System.arraycopy(literalLengths, 0, combined, 0, hlit);
        System.arraycopy(distanceLengths, 0, combined, hlit, hdist);
        encode(combined, hlit + hdist);
        Arrays.fill(alphabet, 0);
        for (var i = 0; i < runs; i++) {
            alphabet[symbols[i]]++;
        }
        builder.limited(alphabet, 19, 7, alphabetLengths);
        var hclen = 19;
        for (var i = 18; i >= 0; i--) {
            if (alphabetLengths[ORDER[i]] != 0) {
                hclen = i + 1;
                break;
            }
        }
        var description = 14 + 3 * hclen;
        for (var i = 0; i < runs; i++) {
            description += alphabetLengths[symbols[i]] + widths[i];
        }
        final var custom = (10 + description + cost(literalLengths, distanceLengths)) >> 3;
        final var fixed = (10 + cost(FIXED_LITERALS, FIXED_DISTANCES)) >> 3;
        final var stored = size + 5 * Math.max(1, (size + 65534) / 65535);
        if (stored <= Math.min(custom, fixed)) {
            var at = 0;
            do {
                final var stop = Math.min(at + 65535, size);
                stored(bits, raw, offset + at, stop - at, last && stop == size);
                at = stop;
            } while (at < size);
        } else if (fixed <= custom) {
            bits.write(last ? 1 : 0, 1);
            bits.write(1, 2);
            tokens(bits, tokens, count, FIXED_LITERALS, FIXED_LITERAL_CODES, FIXED_DISTANCES, FIXED_DISTANCE_CODES);
            bits.write(FIXED_LITERAL_CODES[256], FIXED_LITERALS[256]);
        } else {
            bits.write(last ? 1 : 0, 1);
            bits.write(2, 2);
            codes(literalLengths, literalCodes, counts, next);
            codes(distanceLengths, distanceCodes, counts, next);
            codes(alphabetLengths, alphabetCodes, counts, next);
            bits.write(hlit - 257, 5);
            bits.write(hdist - 1, 5);
            bits.write(hclen - 4, 4);
            for (var i = 0; i < hclen; i++) {
                bits.write(alphabetLengths[ORDER[i]], 3);
            }
            for (var i = 0; i < runs; i++) {
                bits.write(alphabetCodes[symbols[i]], alphabetLengths[symbols[i]]);
                if (widths[i] > 0) {
                    bits.write(values[i], widths[i]);
                }
            }
            tokens(bits, tokens, count, literalLengths, literalCodes, distanceLengths, distanceCodes);
            bits.write(literalCodes[256], literalLengths[256]);
        }
    }

    /**
     * Writes {@code data[offset, offset + size)} as one stored block of at most 65535 bytes.
     *
     * @param bits the destination
     * @param data the input
     * @param offset the first byte
     * @param size the number of bytes
     * @param last whether this is the final block
     */
    static void stored(final Bits bits, final byte[] data, final int offset, final int size, final boolean last) {
        bits.write(last ? 1 : 0, 1);
        bits.write(0, 2);
        bits.align();
        bits.write(size, 16);
        bits.write(~size & 0xFFFF, 16);
        bits.copy(data, offset, size);
    }

    private void tally(final int[] tokens, final int count) {
        Arrays.fill(literals, 0);
        Arrays.fill(distances, 0);
        extra = 0;
        for (var i = 0; i < count; i++) {
            final var token = tokens[i];
            if (token >>> 9 == 0) {
                literals[token]++;
                continue;
            }
            final var length = LENGTH_CODE[token & 0x1FF];
            literals[length]++;
            final var distance = code(token >>> 9);
            distances[distance]++;
            extra += LENGTH_EXTRA[length - 257] + DISTANCE_EXTRA[distance];
        }
        literals[256]++;
    }

    private int cost(final int[] literalLengths, final int[] distanceLengths) {
        var total = extra;
        for (var i = 0; i < literals.length; i++) {
            total += literals[i] * literalLengths[i];
        }
        for (var i = 0; i < distances.length; i++) {
            total += distances[i] * distanceLengths[i];
        }
        return total;
    }

    /** Run-length encodes {@code lengths[0, size)} into the symbol, width and value arrays. */
    private void encode(final int[] lengths, final int size) {
        runs = 0;
        var i = 0;
        while (i < size) {
            final var width = lengths[i];
            if (width == 0) {
                var count = 1;
                while (i + count < size && lengths[i + count] == 0 && count < 138) {
                    count++;
                }
                if (count >= 11) {
                    run(18, 7, count - 11);
                } else if (count >= 3) {
                    run(17, 3, count - 3);
                } else {
                    for (var j = 0; j < count; j++) {
                        run(0, 0, 0);
                    }
                }
                i += count;
            } else {
                run(width, 0, 0);
                i++;
                var count = 0;
                while (i < size && lengths[i] == width && count < 6) {
                    count++;
                    i++;
                }
                if (count >= 3) {
                    run(16, 2, count - 3);
                } else {
                    for (var j = 0; j < count; j++) {
                        run(width, 0, 0);
                    }
                }
            }
        }
    }

    private void run(final int symbol, final int width, final int value) {
        symbols[runs] = symbol;
        widths[runs] = width;
        values[runs] = value;
        runs++;
    }

    private static void tokens(final Bits bits, final int[] tokens, final int count, final int[] literalLengths,
            final int[] literalCodes, final int[] distanceLengths, final int[] distanceCodes) {
        for (var i = 0; i < count; i++) {
            final var token = tokens[i];
            final var distance = token >>> 9;
            if (distance == 0) {
                bits.write(literalCodes[token], literalLengths[token]);
                continue;
            }
            final var length = token & 0x1FF;
            final var symbol = LENGTH_CODE[length];
            bits.write(literalCodes[symbol], literalLengths[symbol]);
            final var more = LENGTH_EXTRA[symbol - 257];
            if (more > 0) {
                bits.write(length - LENGTH_BASE[symbol - 257], more);
            }
            final var code = code(distance);
            bits.write(distanceCodes[code], distanceLengths[code]);
            final var spare = DISTANCE_EXTRA[code];
            if (spare > 0) {
                bits.write(distance - DISTANCE_BASE[code], spare);
            }
        }
    }

    /**
     * The distance code of {@code distance}, as zlib finds it: by distance up to 256, then by 128-distance bucket,
     * since every code from 16 up covers whole buckets.
     */
    private static int code(final int distance) {
        return distance <= 256 ? DISTANCE_SMALL[distance] : DISTANCE_LARGE[(distance - 1) >>> 7];
    }

    /** Canonical codes for {@code lengths}, bit-reversed for LSB-first writing, into {@code values}. */
    private static int[] codes(final int[] lengths, final int[] values, final int[] counts, final int[] next) {
        Arrays.fill(values, 0);
        var longest = 0;
        for (final var width : lengths) {
            longest = Math.max(longest, width);
        }
        if (longest == 0) {
            return values;
        }
        Arrays.fill(counts, 0);
        for (final var width : lengths) {
            if (width > 0) {
                counts[width]++;
            }
        }
        var code = 0;
        for (var i = 1; i <= longest; i++) {
            code = (code + counts[i - 1]) << 1;
            next[i] = code;
        }
        for (var symbol = 0; symbol < lengths.length; symbol++) {
            final var width = lengths[symbol];
            if (width > 0) {
                values[symbol] = Integer.reverse(next[width]++) >>> (32 - width);
            }
        }
        return values;
    }
}
