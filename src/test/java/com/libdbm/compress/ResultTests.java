package com.libdbm.compress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** The {@link Result} types, in the shape of {@code libbigdata-java}'s. */
class ResultTests {

    @Test
    void testOkAndErrCompareByValue() {
        assertEquals(new Ok<Integer, String>(1), new Ok<Integer, String>(1));
        assertEquals(new Ok<Integer, String>(1).hashCode(), new Ok<Integer, String>(1).hashCode());
        assertNotEquals(new Ok<Integer, String>(1), new Ok<Integer, String>(2));
        assertEquals(new Err<Integer, String>("a"), new Err<Integer, String>("a"));
        assertNotEquals(new Ok<Integer, Integer>(1), new Err<Integer, Integer>(1));
    }

    @Test
    void testOkReportsOk() {
        assertTrue(Result.ok(1).ok());
        assertFalse(Result.err("bad").ok());
    }

    @Test
    void testMapTransformsAnOkAndPassesAnErrThrough() {
        final Result<Integer, String> ok = Result.ok(2);
        final Result<Integer, String> err = Result.err("bad");
        assertEquals(Result.ok("2!"), ok.map(value -> value + "!"));
        assertEquals(Result.err("bad"), err.map(value -> value + "!"));
    }

    @Test
    void testThenChainsAnOkAndPassesAnErrThrough() {
        final Result<Integer, String> ok = Result.ok(2);
        final Result<Integer, String> err = Result.err("bad");
        assertEquals(Result.ok(4), ok.then(value -> Result.ok(value * 2)));
        assertEquals(Result.err("bad"), err.then(value -> Result.ok(value * 2)));
    }

    @Test
    void testOrReturnsTheValueOrTheFallback() {
        assertEquals(2, Result.<Integer, String>ok(2).or(9));
        assertEquals(9, Result.<Integer, String>err("bad").or(9));
    }

    @Test
    void testCastPropagatesAnErrAndRejectsAnOk() {
        final Result<Integer, String> err = Result.err("bad");
        final Result<String, String> cast = err.cast();
        assertEquals("bad", cast.error());
        assertThrows(IllegalStateException.class, () -> Result.ok(1).cast());
    }

    @Test
    void testValueAndErrorThrowOnTheWrongCase() {
        assertThrows(IllegalStateException.class, () -> Result.ok(1).error());
        assertThrows(IllegalStateException.class, () -> Result.err("bad").value());
    }

    // A switch over the sealed Result needs no default: a missing case is a compile error, so this compiling is half
    // the check.
    private static String describe(final Result<Integer, ErrorDetails> result) {
        return switch (result) {
            case Ok<Integer, ErrorDetails>(var value) -> "ok " + value;
            case Err<Integer, ErrorDetails>(var error) -> "err " + error.kind() + ": " + error.message();
        };
    }

    @Test
    void testFailCarriesErrorDetails() {
        assertEquals("ok 3", describe(Result.ok(3)));
        assertEquals("err limit: Decompressed size exceeds the limit of 10 bytes",
                describe(Result.fail(Kind.LIMIT, "Decompressed size exceeds the limit of 10 bytes")));
    }

    @Test
    void testErrorDetailsKeepsItsCause() {
        final var cause = new IllegalStateException("underlying");
        final var details = new ErrorDetails(Kind.FORMAT, "bad header", cause);
        assertSame(cause, details.cause());
        assertEquals("format: bad header", details.toString());
    }

    @Test
    void testErrorDetailsCompareByKindAndMessage() {
        final var a = new ErrorDetails(Kind.FORMAT, "x", "one cause");
        final var b = new ErrorDetails(Kind.FORMAT, "x", "another");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals(new Err<Integer, ErrorDetails>(a), new Err<Integer, ErrorDetails>(b));
        assertNotEquals(a, new ErrorDetails(Kind.LIMIT, "x"));
    }

    @Test
    void testKindCoversEveryCategoryOfDecodeFailure() {
        assertEquals(List.of("format", "limit", "unsupported"),
                Arrays.stream(Kind.values()).map(Kind::toString).toList());
    }

    @Test
    void testKindNamesDoNotDependOnTheLocale() {
        final var saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("limit", Kind.LIMIT.toString());
        } finally {
            Locale.setDefault(saved);
        }
    }

    @Test
    void testACompressionExceptionKeepsItsDetailsWhenSerialized() throws IOException, ClassNotFoundException {
        final var details = new ErrorDetails(Kind.LIMIT, "Decompressed size exceeds the limit of 10 bytes",
                new Object());
        final var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(new CompressionException(details));
        }
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            final var copy = (CompressionException) input.readObject();
            assertEquals(details, copy.details());
            assertEquals(Kind.LIMIT, copy.details().kind());
            assertEquals("limit: Decompressed size exceeds the limit of 10 bytes", copy.getMessage());
        }
    }
}
