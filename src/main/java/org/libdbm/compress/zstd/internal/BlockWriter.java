package org.libdbm.compress.zstd.internal;

import java.util.Arrays;
import org.libdbm.compress.internal.Bits;
import org.libdbm.compress.internal.Malformed;

/**
 * The compressed block encoder: the literals section (Huffman when that is smaller, raw otherwise) and the sequences
 * section (codes, per-code table modes, and the interleaved FSE bitstream). A block with no sequences is its literals
 * alone; one whose encoding fails is reported as empty so the frame writes it raw, unless {@code validate} or
 * {@code strict} is set, when it throws.
 */
final class BlockWriter {

    private static final int[] LL_CODES = codes(Sequences.LL_BASE);
    private static final int[] ML_CODES = codes(Sequences.ML_BASE);
    private static final Coder LL_DEFAULT = new Coder(6, 35).build(Sequences.LL_NORM, 6, 35);
    private static final Coder OF_DEFAULT = new Coder(5, 31).build(Sequences.OF_NORM, 5, 31);
    private static final Coder ML_DEFAULT = new Coder(6, 52).build(Sequences.ML_NORM, 6, 52);

    private final Finder finder;
    private final boolean validate;
    private final boolean strict;
    private HuffmanWriter huffman = new HuffmanWriter();
    /** The tree the decoder holds from the last block written with one, which a block may reuse (type 3). */
    private HuffmanWriter previous = new HuffmanWriter();
    /** Whether {@link #previous} is a tree the decoder holds. */
    private boolean reusable;
    private final Distribution lengths = new Distribution(35);
    private final Distribution offsets = new Distribution(31);
    private final Distribution matches = new Distribution(52);
    private final Coder literalCoder = new Coder(9, 35);
    private final Coder offsetCoder = new Coder(8, 31);
    private final Coder matchCoder = new Coder(9, 52);
    private final Bits literalHeader = new Bits();
    private final Bits offsetHeader = new Bits();
    private final Bits matchHeader = new Bits();
    private final Bits stream = new Bits();
    private final int[] counts = new int[256];
    /** Four interleaved histograms, so consecutive increments rarely wait on the same counter. */
    private final int[] tally = new int[1024];
    private final byte[] tree = new byte[129];
    private byte[] literals = new byte[Frame.MAX_BLOCK];
    private byte[] huffmanOutput = new byte[0];
    private byte[] literalCodes = new byte[0];
    private byte[] offsetCodes = new byte[0];
    private byte[] matchCodes = new byte[0];
    private byte[] block = new byte[0];
    private Validator checker;

    /**
     * An encoder searching {@code depth} candidates for matches of at least {@code min} bytes.
     *
     * @param depth the match search depth
     * @param min the shortest match
     * @param nice the match length that ends a search
     * @param strength how fast the search skips ahead after misses
     * @param fast whether to use the double-fast search instead of hash chains
     * @param chain the chain size as bits
     * @param validate whether each block is decoded and compared before it is used, throwing when they differ
     * @param strict whether an encoding failure throws instead of falling back to a raw block
     */
    BlockWriter(final int depth, final int min, final int nice, final int strength, final boolean fast,
            final int chain, final boolean validate, final boolean strict) {
        this.finder = new Finder(depth, min, nice, strength, fast, chain);
        this.validate = validate;
        this.strict = strict;
    }

    private static int[] codes(final int[] bases) {
        final var codes = new int[1024];
        for (var i = 0; i < codes.length; i++) {
            codes[i] = symbol(bases, i);
        }
        return codes;
    }

    private static int symbol(final int[] bases, final int value) {
        var low = 0;
        var high = bases.length - 1;
        while (low < high) {
            final var middle = (low + high + 1) >> 1;
            if (bases[middle] <= value) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        return low;
    }

    /**
     * The block's bytes after {@link #encode}: valid up to the length it returned.
     *
     * @return the buffer
     */
    byte[] bytes() {
        return block;
    }

    /**
     * Starts a frame in stream mode over {@code buffer}, which the stream slides through: the match tables persist
     * across its blocks.
     *
     * @param buffer the stream's buffer
     * @param window the frame's window size, which no match reaches
     */
    void stream(final byte[] buffer, final int window) {
        finder.stream(buffer, window);
        reusable = false;
        if (checker != null) {
            checker.reset();
            checker.forget();
        }
    }

    /**
     * Moves the match tables back by {@code shift}, after the stream moved its buffer's last bytes to the front.
     *
     * @param shift how far the bytes moved
     */
    void slide(final int shift) {
        finder.slide(shift);
        if (checker != null) {
            checker.forget();
        }
    }

    /**
     * Starts a frame in frame mode over {@code data[base, base + total)}: the match tables persist across its blocks.
     *
     * @param data the input
     * @param base the frame's first byte
     * @param total the frame's length
     */
    void frame(final byte[] data, final int base, final int total) {
        finder.prepare(data, base, total);
        reusable = false;
        if (checker != null) {
            checker.reset();
            checker.forget();
        }
    }

    /**
     * Undoes the last block's repeat offset updates, when the frame writes it raw or RLE instead.
     */
    void discard() {
        finder.restore();
        reusable = false;
        if (checker != null) {
            checker.reset();
        }
    }

    /**
     * Encodes {@code data[base + from, base + end)} as a compressed block body, with {@code data[base, base + from)} as
     * history, which the tables already hold (after {@link #frame} or {@link #stream}).
     *
     * @param data the input
     * @param base the position counted as 0
     * @param from the first position of the block
     * @param end the end of the block
     * @return the body's length, or 0 when the block should be written raw
     */
    int encode(final byte[] data, final int base, final int from, final int end) {
        finder.save();
        try {
            final var trailing = finder.next(from, end);
            final var count = finder.literals(data, base, from, trailing, end, literals);
            reserve(16 + count + count / 2 + 64 + finder.count * 16);
            var position = literalSection(count);
            position = sequenceSection(position);
            if (validate) {
                validator().check(block, position, data, base, from, end, finder.saved());
            }
            return position;
        } catch (final IllegalStateException | Malformed error) {
            if (validate || strict) {
                throw new IllegalStateException("compressed block encoding failed: " + error.getMessage(), error);
            }
            finder.restore();
            return 0;
        }
    }

    private Validator validator() {
        if (checker == null) {
            checker = new Validator();
        }
        return checker;
    }

    private void reserve(final int room) {
        if (block.length < room) {
            block = Arrays.copyOf(block, Math.max(room, block.length * 2));
        }
    }

    private int literalSection(final int count) {
        if (count >= 4 && Arrays.mismatch(literals, 0, count - 1, literals, 1, count) < 0) {
            var position = 0;
            if (count < 32) {
                block[position++] = (byte) ((count << 3) | 1);
            } else if (count < 4096) {
                block[position++] = (byte) (((count & 0x0F) << 4) | 0x05);
                block[position++] = (byte) (count >> 4);
            } else {
                block[position++] = (byte) (((count & 0x0F) << 4) | 0x0D);
                block[position++] = (byte) (count >> 4);
                block[position++] = (byte) (count >> 12);
            }
            block[position++] = literals[0];
            return position;
        }
        if (count >= 64) {
            final var huffman = huffmanSection(count);
            if (huffman > 0) {
                return huffman;
            }
        }
        var position = 0;
        if (count < 32) {
            block[position++] = (byte) (count << 3);
        } else if (count < 4096) {
            block[position++] = (byte) (((count & 0x0F) << 4) | 0x04);
            block[position++] = (byte) (count >> 4);
        } else {
            block[position++] = (byte) (((count & 0x0F) << 4) | 0x0C);
            block[position++] = (byte) (count >> 4);
            block[position++] = (byte) (count >> 12);
        }
        System.arraycopy(literals, 0, block, position, count);
        return position + count;
    }

    /** The Huffman literals section in {@link #block}, or 0 when it would not be smaller than the raw literals. */
    private int huffmanSection(final int count) {
        Arrays.fill(tally, 0);
        var at = 0;
        for (; at + 4 <= count; at += 4) {
            tally[literals[at] & 0xFF]++;
            tally[256 + (literals[at + 1] & 0xFF)]++;
            tally[512 + (literals[at + 2] & 0xFF)]++;
            tally[768 + (literals[at + 3] & 0xFF)]++;
        }
        for (; at < count; at++) {
            tally[literals[at] & 0xFF]++;
        }
        var highest = 0;
        var distinct = 0;
        var largest = 0;
        for (var value = 0; value < 256; value++) {
            final var total = tally[value] + tally[256 + value] + tally[512 + value] + tally[768 + value];
            counts[value] = total;
            if (total > 0) {
                highest = value;
                distinct++;
                largest = Math.max(largest, total);
            }
        }
        // zstd's test for literals Huffman coding cannot shrink: no byte much more frequent than the rest.
        if (distinct < 2 || largest <= (count >> 7) + 4) {
            return 0;
        }
        final var four = count >= 256;
        final var reuse = reusable ? previous.cost(counts, highest, four) : -1;
        if (reuse > 0 && reuse < count && count < 1024) {
            final var encoded = streams(previous, count, four);
            if (encoded > 0 && encoded < count) {
                return assemble(3, count, encoded, 0, encoded, four);
            }
        }
        huffman.build(counts, highest);
        final var description = huffman.weights(tree);
        if (description < 0) {
            return 0;
        }
        final var fresh = huffman.cost(counts, highest, four);
        if (reuse > 0 && reuse <= description + fresh) {
            final var encoded = streams(previous, count, four);
            if (encoded > 0 && encoded < count) {
                return assemble(3, count, encoded, 0, encoded, four);
            }
        }
        final var encoded = streams(huffman, count, four);
        if (encoded < 0) {
            return 0;
        }
        final var compressed = description + encoded;
        if (compressed >= count) {
            return 0;
        }
        final var written = assemble(2, count, compressed, description, encoded, four);
        final var swap = previous;
        previous = huffman;
        huffman = swap;
        reusable = true;
        return written;
    }

    /** Encodes the literals with {@code writer}'s codes into the Huffman output, as one stream or four. */
    private int streams(final HuffmanWriter writer, final int count, final boolean four) {
        if (huffmanOutput.length < writer.bound(count)) {
            huffmanOutput = new byte[writer.bound(count)];
        }
        return four ? writer.quad(literals, count, huffmanOutput, 0)
                : writer.single(literals, count, huffmanOutput, 0);
    }

    /**
     * Writes a Huffman literal section of {@code type} (2 with a tree description, 3 reusing the previous tree): its
     * header, the description and the encoded streams. Returns the section's length.
     */
    private int assemble(final int type, final int count, final int compressed, final int description,
            final int encoded, final boolean four) {
        final int format;
        final int bytes;
        final int width;
        if (count < 1024 && compressed < 1024) {
            format = four ? 1 : 0;
            bytes = 3;
            width = 10;
        } else if (count < 16384 && compressed < 16384) {
            format = 2;
            bytes = 4;
            width = 14;
        } else {
            format = 3;
            bytes = 5;
            width = 18;
        }
        final var range = (1L << width) - 1;
        var header = (type | format << 2) + ((count & range) << 4) + ((compressed & range) << (4 + width));
        for (var i = 0; i < bytes; i++) {
            block[i] = (byte) header;
            header >>>= 8;
        }
        if (description > 0) {
            System.arraycopy(tree, 0, block, bytes, description);
        }
        System.arraycopy(huffmanOutput, 0, block, bytes + description, encoded);
        return bytes + compressed;
    }

    private int sequenceSection(final int start) {
        final var count = finder.count;
        var position = start;
        if (count < 128) {
            block[position++] = (byte) count;
        } else if (count < 0x7F00) {
            block[position++] = (byte) (128 + (count >> 8));
            block[position++] = (byte) count;
        } else {
            block[position++] = (byte) 0xFF;
            block[position++] = (byte) (count - 0x7F00);
            block[position++] = (byte) ((count - 0x7F00) >> 8);
        }
        if (count == 0) {
            return position;
        }
        compute(count);
        lengths.tally(literalCodes, count);
        offsets.tally(offsetCodes, count);
        matches.tally(matchCodes, count);
        final var llMode = lengths.mode(Sequences.LL_NORM, 6, 9, literalHeader);
        final var ofMode = offsets.mode(Sequences.OF_NORM, 5, 8, offsetHeader);
        final var mlMode = matches.mode(Sequences.ML_NORM, 6, 9, matchHeader);
        block[position++] = (byte) (llMode << 6 | ofMode << 4 | mlMode << 2);
        position = table(llMode, lengths, literalHeader, position);
        position = table(ofMode, offsets, offsetHeader, position);
        position = table(mlMode, matches, matchHeader, position);
        final var ll = coder(llMode, lengths, literalCoder, LL_DEFAULT, 35);
        final var of = coder(ofMode, offsets, offsetCoder, OF_DEFAULT, 31);
        final var ml = coder(mlMode, matches, matchCoder, ML_DEFAULT, 52);
        stream.clear();
        final var last = count - 1;
        var mlState = ml == null ? 0 : ml.begin(matchCodes[last]);
        var ofState = of == null ? 0 : of.begin(offsetCodes[last]);
        var llState = ll == null ? 0 : ll.begin(literalCodes[last]);
        extras(last);
        for (var i = count - 2; i >= 0; i--) {
            if (of != null) {
                ofState = of.encode(stream, ofState, offsetCodes[i]);
            }
            if (ml != null) {
                mlState = ml.encode(stream, mlState, matchCodes[i]);
            }
            if (ll != null) {
                llState = ll.encode(stream, llState, literalCodes[i]);
            }
            extras(i);
        }
        if (ml != null) {
            ml.finish(stream, mlState);
        }
        if (of != null) {
            of.finish(stream, ofState);
        }
        if (ll != null) {
            ll.finish(stream, llState);
        }
        stream.write(1, 1);
        final var bits = stream.bytes();
        reserve(position + stream.length());
        System.arraycopy(bits, 0, block, position, stream.length());
        return position + stream.length();
    }

    private int table(final int mode, final Distribution distribution, final Bits header, final int position) {
        if (mode == 2) {
            final var bytes = header.bytes();
            System.arraycopy(bytes, 0, block, position, header.length());
            return position + header.length();
        }
        if (mode == 1) {
            block[position] = (byte) distribution.single();
            return position + 1;
        }
        return position;
    }

    private static Coder coder(final int mode, final Distribution distribution, final Coder custom,
            final Coder defaults, final int highest) {
        return switch (mode) {
            case 0 -> defaults;
            case 2 -> custom.build(distribution.normalized, distribution.log, highest);
            default -> null;
        };
    }

    private void compute(final int count) {
        if (literalCodes.length < count) {
            literalCodes = new byte[count];
            offsetCodes = new byte[count];
            matchCodes = new byte[count];
        }
        for (var i = 0; i < count; i++) {
            final var run = finder.runs[i];
            final var length = finder.lengths[i];
            final var offset = finder.offsets[i];
            literalCodes[i] = (byte) (run < 1024 ? LL_CODES[run] : symbol(Sequences.LL_BASE, run));
            matchCodes[i] = (byte) (length < 1024 ? ML_CODES[length] : symbol(Sequences.ML_BASE, length));
            offsetCodes[i] = (byte) (31 - Integer.numberOfLeadingZeros(offset));
        }
    }

    private void extras(final int index) {
        final var literal = literalCodes[index];
        stream.write(finder.runs[index] - Sequences.LL_BASE[literal], Sequences.LL_BITS[literal]);
        final var match = matchCodes[index];
        stream.write(finder.lengths[index] - Sequences.ML_BASE[match], Sequences.ML_BITS[match]);
        final var offset = offsetCodes[index];
        stream.write(finder.offsets[index] - (1 << offset), Sequences.OF_BITS[offset]);
    }

    /**
     * Decodes an encoded block with its history and repeat offsets, and throws {@link IllegalStateException} when the
     * output differs from the source. It keeps the decoded history between blocks of a frame, sliding it to the
     * {@link FrameWriter#WINDOW_LIMIT} a match may reach, so each byte is copied a bounded number of times.
     */
    private static final class Validator {

        private final Literals literals = new Literals();
        private final Sequences sequences = new Sequences();
        private byte[] output = new byte[0];
        /** The input position of {@code output[0]}. */
        private int first;
        /** The end of the history {@code output} holds, as an input position, or -1 when it holds none. */
        private int last = -1;

        /** Forgets the Huffman tree, after a block the decoder does not see. */
        void reset() {
            literals.reset();
        }

        /** Forgets the history, at the start of a frame or after the input moved. */
        void forget() {
            last = -1;
        }

        void check(final byte[] block, final int size, final byte[] data, final int base, final int from,
                final int end, final int[] repeats) {
            final var reach = FrameWriter.WINDOW_LIMIT;
            if (last < 0 || from < last) {
                first = from - Math.min(from, reach);
                last = first;
            }
            if (from - first > reach && end - first > output.length) {
                final var start = from - reach;
                if (start < last) {
                    System.arraycopy(output, start - first, output, 0, last - start);
                } else {
                    last = start;
                }
                first = start;
            }
            if (output.length < end - first) {
                output = Arrays.copyOf(output, Math.max(end - first, 2 * output.length));
            }
            // History the encoder wrote without this validator, such as raw and RLE blocks.
            System.arraycopy(data, base + last, output, last - first, from - last);
            last = -1;
            sequences.reset(repeats[0], repeats[1], repeats[2]);
            final var after = literals.decode(block, 0, size);
            final var produced = sequences.execute(block, after, size, literals, output, 0, from - first, end - first,
                    end - first, -1);
            if (produced != end - first) {
                throw new IllegalStateException("block validation size mismatch: " + (produced + first) + " != "
                        + end);
            }
            for (var i = from; i < end; i++) {
                if (output[i - first] != data[base + i]) {
                    throw new IllegalStateException("block validation byte mismatch at " + i);
                }
            }
            last = end;
        }
    }
}
