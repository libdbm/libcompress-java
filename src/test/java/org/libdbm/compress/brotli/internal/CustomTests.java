package org.libdbm.compress.brotli.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.libdbm.compress.CompressionException;
import org.libdbm.compress.Kind;
import org.libdbm.compress.brotli.BrotliCodec;
import org.libdbm.compress.brotli.BrotliOptions;
import org.libdbm.compress.brotli.internal.Handmade.Command;
import org.libdbm.compress.support.Streaming;
import org.libdbm.compress.support.Tools;

/**
 * Hand-built streams, invalid commands and meta-block limits: streams that reach features the reference fixtures do
 * not (context mode MSB6, NPOSTFIX 2, the omit-first transforms, uppercasing of multi-byte UTF-8). They must decode,
 * and in the interop profile decode as {@code brotli -d} does.
 */
class CustomTests {

    private static final BrotliCodec CODEC = new BrotliCodec();

    /** Literal trees selected through random context maps, one stream per context mode. */
    private static List<byte[]> modes() {
        final var random = new Random(3);
        final var streams = new ArrayList<byte[]>();
        for (var mode = 0; mode < 4; mode++) {
            final var map = new int[64];
            for (var c = 0; c < 64; c++) {
                map[c] = random.nextInt(4);
            }
            streams.add(Handmade.stream(List.of(Command.of(new int[300])), 300, 0, 0, mode,
                    new int[] {0x20, 0x61, 0xC3, 0x8F}, map));
        }
        return streams;
    }

    /** Distances under every NPOSTFIX and three NDIRECT values each. */
    private static List<byte[]> distances() {
        final var random = new Random(5);
        final var literals = new int[200];
        for (var i = 0; i < literals.length; i++) {
            literals[i] = random.nextInt(256);
        }
        final var streams = new ArrayList<byte[]>();
        for (var postfix = 0; postfix < 4; postfix++) {
            for (final var direct : new int[] {0, 1 << postfix, 15 << postfix}) {
                final var commands = new ArrayList<Command>();
                commands.add(Command.copy(literals, 30_000, 200));
                for (final var distance : new int[] {1, 2, 3, 7, 16, 17, 100, 1000, 30_199}) {
                    commands.add(Command.copy(new int[] {random.nextInt(256)}, 5, distance));
                }
                commands.add(Command.of(1));
                streams.add(Handmade.stream(commands, 200 + 30_000 + 9 * 6 + 1, postfix, direct, 0, null, null));
            }
        }
        return streams;
    }

    /** All 16 short distance codes and the implied distance. */
    private static byte[] shortest() {
        final var literals = new int[200];
        for (var i = 0; i < literals.length; i++) {
            literals[i] = i;
        }
        // A literals-only command (copy 0) may only end the meta-block, so the literals come with the first copy.
        final var commands = new ArrayList<Command>();
        commands.add(Command.copy(literals, 3, 50));
        for (final var distance : new int[] {60, 70, 80}) {
            commands.add(Command.copy(new int[0], 3, distance));
        }
        for (var code = 0; code < 16; code++) {
            commands.add(new Command(new int[] {code}, 3, 0, code, false));
        }
        commands.add(new Command(new int[0], 4, 0, -1, true));
        commands.add(Command.of(9));
        return Handmade.stream(commands, 200 + 4 * 3 + 16 * 4 + 4 + 1);
    }

    /** Every transform of the first word and of a two- and a three-byte UTF-8 word, where the dictionary has them. */
    private static byte[] transforms() {
        final var words = new ArrayList<int[]>();
        final var bytes = Dictionary.bytes();
        for (final var length : new int[] {4, 5, 9, 13, 24}) {
            final var count = 1 << Dictionary.BITS[length];
            words.add(new int[] {length, 0});
            for (final var range : new int[][] {{0xC0, 0xE0}, {0xE0, 0x100}}) {
                for (var index = 0; index < count; index++) {
                    final var value = bytes[Dictionary.OFFSETS[length] + index * length] & 0xFF;
                    if (value >= range[0] && value < range[1]) {
                        words.add(new int[] {length, index});
                        break;
                    }
                }
            }
        }
        final var commands = new ArrayList<Command>();
        var size = 0;
        for (var transform = 0; transform < Dictionary.TRANSFORMS; transform++) {
            for (final var word : words) {
                commands.add(Command.copy(new int[0], word[0], Handmade.reach(word[0], word[1], transform, size)));
                size += Handmade.word(word[0], transform);
            }
        }
        return Handmade.stream(commands, size);
    }

    private static List<byte[]> valid() {
        final var streams = new ArrayList<byte[]>();
        streams.addAll(modes());
        streams.addAll(distances());
        streams.add(shortest());
        streams.add(transforms());
        return streams;
    }

    private static Map<String, byte[]> invalid() {
        final var literals = new int[10];
        for (var i = 0; i < literals.length; i++) {
            literals[i] = 65 + i;
        }
        final var cases = new LinkedHashMap<String, byte[]>();
        cases.put("a dictionary word shorter than 4", Handmade.stream(List.of(Command.copy(literals, 3, 11)), 13));
        cases.put("a dictionary transform above 120",
                Handmade.stream(List.of(Command.copy(new int[0], 4, Handmade.reach(4, 0, 121, 0))), 10));
        // After a copy from distance 1, code 4 (last distance - 1) is 0.
        cases.put("a short distance code below 1", Handmade.stream(List.of(Command.copy(literals, 2, 1),
                new Command(new int[0], 2, 0, 4, false)), 14));
        cases.put("a copy past MLEN", Handmade.stream(List.of(Command.copy(literals, 8, 5)), 14));
        cases.put("an insert past MLEN", Handmade.stream(List.of(Command.of(literals)), 9));
        cases.put("a dictionary word past MLEN",
                Handmade.stream(List.of(Command.copy(new int[0], 4, Handmade.reach(4, 0, 0, 0))), 3));
        return cases;
    }

    @Test
    void testHandBuiltStreamsDecode() {
        final var sizes = new ArrayList<Integer>();
        for (final var stream : valid()) {
            final var result = CODEC.decompress(stream);
            assertEquals(true, result.ok(), () -> result.error().toString());
            sizes.add(result.value().length);
        }
        assertEquals(List.of(300, 300, 300, 300), sizes.subList(0, 4), "the context mode streams");
    }

    @Test
    void testLiteralTreesFollowTheContextMode() {
        // The same map selects different trees under different modes, so the streams' outputs differ.
        final var streams = modes();
        assertNotEquals(new String(CODEC.decompress(streams.getFirst()).value()),
                new String(CODEC.decompress(streams.get(1)).value()));
    }

    @Test
    void testInvalidCommandsAreRejected() {
        for (final var entry : invalid().entrySet()) {
            assertEquals(Kind.FORMAT, CODEC.decompress(entry.getValue()).error().kind(), entry.getKey());
        }
    }

    @Test
    void testTheLimitCapsACompressedMetaBlock() {
        final var stream = Handmade.stream(List.of(Command.of('h', 'e', 'l', 'l', 'o')), 5);
        assertEquals(Kind.LIMIT, new BrotliCodec(BrotliOptions.defaults().withLimit(4)).decompress(stream).error()
                .kind());
        assertArrayEquals("hello".getBytes(),
                new BrotliCodec(BrotliOptions.defaults().withLimit(5)).decompress(stream).value());
    }

    @Test
    void testTheLimitIsCheckedBeforeAMetaBlockIsDecoded() {
        // MLEN claims 16MB; the commands are never read.
        final var stream = Handmade.stream(List.of(Command.of('x')), 1 << 24);
        assertEquals(Kind.LIMIT, new BrotliCodec(BrotliOptions.defaults().withLimit(1 << 20)).decompress(stream)
                .error().kind());
    }

    @Test
    void testTheStreamLimitIsCheckedBeforeAMetaBlockIsDecoded() {
        // MLEN claims 16MB and the commands are cut off: the limit fails it, without waiting for more input.
        final var stream = Handmade.stream(List.of(Command.of('x')), 1 << 24);
        final var codec = new BrotliCodec(BrotliOptions.defaults().withLimit(1 << 20));
        final var error = assertThrows(CompressionException.class,
                () -> Streaming.decompress(codec, Arrays.copyOf(stream, 8), 1));
        assertEquals(Kind.LIMIT, error.details().kind());
    }

    @Test
    @Tag("interop")
    void testHandBuiltStreamsDecodeAsTheBrotliToolDoes() {
        Tools.require("brotli");
        for (final var stream : valid()) {
            assertArrayEquals(Tools.run(stream, "brotli", "-d", "-c"), CODEC.decompress(stream).value());
        }
    }

    @Test
    @Tag("interop")
    void testTheBrotliToolRejectsTheInvalidCommands() {
        Tools.require("brotli");
        for (final var entry : invalid().entrySet()) {
            assertNotEquals(0, Tools.execute(entry.getValue(), "brotli", "-d", "-c").status(), entry.getKey());
        }
    }
}
