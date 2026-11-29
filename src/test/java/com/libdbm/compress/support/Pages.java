package com.libdbm.compress.support;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The compressed pages of a Parquet file, found through the footer's column metadata. It reads only what tests need
 * from the Thrift compact protocol and is not a Parquet reader.
 */
public final class Pages {

    /**
     * A compressed page.
     *
     * @param codec the Parquet compression codec number
     * @param size the declared uncompressed size
     * @param data the compressed bytes
     */
    public record Page(int codec, int size, byte[] data) {
    }

    private Pages() {
    }

    /**
     * Every page of every column chunk in {@code file}.
     *
     * @param file the Parquet file
     * @return the pages, in file order
     */
    public static List<Page> read(final byte[] file) {
        final var footer = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).getInt(file.length - 8);
        final var metadata = new Reader(file, file.length - 8 - footer).struct();
        final var pages = new ArrayList<Page>();
        for (final var group : (List<?>) metadata.get(4)) {
            for (final var column : (List<?>) ((Map<?, ?>) group).get(1)) {
                final var chunk = (Map<?, ?>) ((Map<?, ?>) column).get(3);
                final var dictionary = (Long) chunk.get(11);
                final var data = (Long) chunk.get(9);
                var position = (int) (long) (dictionary != null && dictionary < data ? dictionary : data);
                final var end = position + (int) (long) (Long) chunk.get(7);
                while (position < end) {
                    final var reader = new Reader(file, position);
                    final var header = reader.struct();
                    final var size = (int) (long) (Long) header.get(3);
                    pages.add(new Page((int) (long) (Long) chunk.get(4), (int) (long) (Long) header.get(2),
                            Arrays.copyOfRange(file, reader.position, reader.position + size)));
                    position = reader.position + size;
                }
            }
        }
        return pages;
    }

    /** Thrift compact protocol values: structs as maps from field id, lists as lists, integers as longs. */
    private static final class Reader {

        private final byte[] data;
        private int position;

        Reader(final byte[] data, final int position) {
            this.data = data;
            this.position = position;
        }

        private int next() {
            return data[position++] & 0xFF;
        }

        private long varint() {
            var result = 0L;
            var shift = 0;
            while (true) {
                final var value = next();
                result |= (long) (value & 0x7F) << shift;
                shift += 7;
                if (value < 0x80) {
                    return result;
                }
            }
        }

        private long zigzag() {
            final var value = varint();
            return (value >>> 1) ^ -(value & 1);
        }

        private Object value(final int type) {
            return switch (type) {
                case 1, 2 -> type == 1;
                case 3 -> (long) next();
                case 4, 5, 6 -> zigzag();
                case 7 -> {
                    position += 8;
                    yield null;
                }
                case 8 -> {
                    final var length = (int) varint();
                    position += length;
                    yield Arrays.copyOfRange(data, position - length, position);
                }
                case 9, 10 -> {
                    final var header = next();
                    var count = header >> 4;
                    if (count == 15) {
                        count = (int) varint();
                    }
                    final var values = new ArrayList<>();
                    for (var i = 0; i < count; i++) {
                        values.add(value(header & 0x0F));
                    }
                    yield values;
                }
                case 12 -> struct();
                default -> throw new IllegalStateException("unsupported Thrift type " + type);
            };
        }

        Map<Integer, Object> struct() {
            final var fields = new HashMap<Integer, Object>();
            var last = 0;
            while (true) {
                final var header = next();
                if (header == 0) {
                    return fields;
                }
                final var delta = header >> 4;
                last = delta != 0 ? last + delta : (int) zigzag();
                fields.put(last, value(header & 0x0F));
            }
        }
    }
}
