package com.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import com.libdbm.compress.noop.NoopCodec;

/** The {@link NoopCodec} streams: pass-through, the cumulative limit, mark support and closing. */
class NoopStreamTests {

    private static final byte[] DATA = "streamed through unchanged".getBytes();

    @Test
    void testOutputPassesDataThroughUnchanged() throws IOException {
        final var sink = new ByteArrayOutputStream();
        try (var output = new NoopCodec().output(sink)) {
            output.write(DATA, 0, 4);
            output.write(DATA[4]);
            output.write(DATA, 5, DATA.length - 5);
        }
        assertArrayEquals(DATA, sink.toByteArray());
    }

    @Test
    void testInputPassesDataThroughUnchanged() throws IOException {
        try (var input = new NoopCodec().input(new ByteArrayInputStream(DATA))) {
            assertArrayEquals(DATA, input.readAllBytes());
        }
    }

    @Test
    void testSingleByteReadsEndWithMinusOne() throws IOException {
        try (var input = new NoopCodec().input(new ByteArrayInputStream(new byte[] {7, (byte) 200}))) {
            assertEquals(7, input.read());
            assertEquals(200, input.read());
            assertEquals(-1, input.read());
            assertEquals(-1, input.read(new byte[4], 0, 4));
        }
    }

    @Test
    void testAZeroLengthReadReturnsZero() throws IOException {
        try (var input = new NoopCodec().input(new ByteArrayInputStream(DATA))) {
            assertEquals(0, input.read(new byte[4], 0, 0));
        }
    }

    @Test
    void testInputEnforcesTheCumulativeLimit() throws IOException {
        try (var input = new NoopCodec(10).input(new ByteArrayInputStream(DATA))) {
            final var error = assertThrows(CompressionException.class, input::readAllBytes);
            assertEquals(Kind.LIMIT, error.details().kind());
            assertEquals("Decompressed size exceeds the limit of 10 bytes", error.details().message());
        }
    }

    @Test
    void testInputStaysFailedAfterTheLimit() throws IOException {
        try (var input = new NoopCodec(10).input(new ByteArrayInputStream(DATA))) {
            assertThrows(CompressionException.class, () -> input.read(new byte[16], 0, 16));
            assertThrows(CompressionException.class, () -> input.read(new byte[4], 0, 4));
            assertThrows(CompressionException.class, input::read);
        }
    }

    @Test
    void testInputDoesNotSupportMark() throws IOException {
        try (var input = new NoopCodec().input(new ByteArrayInputStream(DATA))) {
            assertFalse(input.markSupported());
            assertThrows(IOException.class, input::reset);
        }
    }

    @Test
    void testInputAtTheLimitSucceeds() throws IOException {
        try (var input = new NoopCodec(DATA.length).input(new ByteArrayInputStream(DATA))) {
            assertArrayEquals(DATA, input.readAllBytes());
        }
    }

    @Test
    void testCloseReachesTheWrappedStreams() throws IOException {
        final var outer = new AtomicBoolean();
        final var inner = new AtomicBoolean();
        new NoopCodec().output(new FilterOutputStream(new ByteArrayOutputStream()) {
            @Override
            public void close() {
                outer.set(true);
            }
        }).close();
        new NoopCodec().input(new FilterInputStream(new ByteArrayInputStream(DATA)) {
            @Override
            public void close() {
                inner.set(true);
            }
        }).close();
        assertTrue(outer.get());
        assertTrue(inner.get());
    }

    @Test
    void testTheExceptionMessageIsTheDetails() {
        final var error = new CompressionException(new ErrorDetails(Kind.FORMAT, "bad frame"));
        assertEquals("format: bad frame", error.getMessage());
    }

    @Test
    void testNegativeSkipDoesNotBypassLimit() throws IOException {
        final var source = new FilterInputStream(new ByteArrayInputStream(DATA)) {
            @Override
            public long skip(final long count) {
                return -100;
            }
        };
        try (var input = new NoopCodec(5).input(source)) {
            assertEquals(5, input.read(new byte[5], 0, 5));
            assertEquals(0, input.skip(10));
            final var error = assertThrows(CompressionException.class, input::read);
            assertEquals(Kind.LIMIT, error.details().kind());
        }
    }

    @Test
    void testClosedStreamsRejectReadsAndWrites() throws IOException {
        final var output = new NoopCodec().output(new ByteArrayOutputStream());
        output.close();
        output.close();
        assertThrows(IOException.class, () -> output.write(1));
        assertThrows(IOException.class, () -> output.write(DATA, 0, DATA.length));
        final var input = new NoopCodec().input(new ByteArrayInputStream(DATA));
        input.close();
        input.close();
        assertThrows(IOException.class, input::read);
        assertThrows(IOException.class, () -> input.read(new byte[4], 0, 4));
        assertThrows(IOException.class, () -> input.skip(1));
    }
}
