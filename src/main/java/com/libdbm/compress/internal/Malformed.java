package com.libdbm.compress.internal;

import java.io.Serial;
import com.libdbm.compress.Kind;

/**
 * Thrown inside decoders for an expected decode failure, and converted to an {@code Err} by
 * {@link BlockDecompressor} at the API boundary. It records no stack trace, so throwing it is cheap. Decoders throw
 * nothing else on bad input: any other exception is a defect and propagates.
 */
public final class Malformed extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final Kind kind;
    private final boolean hard;

    /**
     * A failure of {@code kind}.
     *
     * @param kind what kind of failure
     * @param message why decoding failed
     */
    public Malformed(final Kind kind, final String message) {
        this(kind, message, false);
    }

    private Malformed(final Kind kind, final String message, final boolean hard) {
        super(message, null, false, false);
        this.kind = kind;
        this.hard = hard;
    }

    /**
     * Malformed input.
     *
     * @param message what is wrong with the input
     * @return the exception to throw
     */
    public static Malformed format(final String message) {
        return new Malformed(Kind.FORMAT, message, false);
    }

    /**
     * Output that would exceed a buffer capacity of {@code limit} bytes; a larger buffer may succeed.
     *
     * @param limit the limit, in bytes
     * @return the exception to throw
     */
    public static Malformed limit(final long limit) {
        return new Malformed(Kind.LIMIT, "decompressed size exceeds the limit of " + limit + " bytes", false);
    }

    /**
     * Output that would exceed the codec's configured limit of {@code limit} bytes; a larger buffer cannot help.
     *
     * @param limit the configured limit, in bytes
     * @return the exception to throw
     */
    public static Malformed exceeded(final long limit) {
        return new Malformed(Kind.LIMIT, "decompressed size exceeds the limit of " + limit + " bytes", true);
    }

    /**
     * Output that must be held in one array but is longer than {@link Blocks#MAX}, whatever the limit allows; no
     * larger buffer can help.
     *
     * @return the exception
     */
    public static Malformed largest() {
        return new Malformed(Kind.LIMIT, "decompressed size exceeds the largest array of " + Blocks.MAX + " bytes",
                true);
    }

    /**
     * A frame whose window, {@code window} bytes, is larger than the {@code widest} the codec accepts; a larger
     * buffer cannot help.
     *
     * @param window the frame's window, in bytes
     * @param widest the largest window accepted, in bytes
     * @return the exception
     */
    public static Malformed window(final long window, final long widest) {
        return new Malformed(Kind.LIMIT, "frame window of " + window + " bytes exceeds the largest accepted window of "
                + widest + " bytes", true);
    }

    /**
     * What kind of failure this is.
     *
     * @return the kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Whether this limit failure exceeds the codec's configured limit rather than a growable buffer capacity.
     *
     * @return true if retrying with a larger buffer cannot succeed
     */
    public boolean hard() {
        return hard;
    }
}
