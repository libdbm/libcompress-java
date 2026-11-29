package com.libdbm.compress;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serial;

/**
 * A decode failure reported by a stream from {@link Codec#input(java.io.InputStream)}. The JDK stream types give no
 * other channel for it, so this is the one place the library throws for bad input; the block API returns a
 * {@link Result} instead. Serializing it keeps the kind and message of its details, but not their cause.
 */
public final class CompressionException extends IOException {

    @Serial
    private static final long serialVersionUID = 1L;

    /** The kind of the details, kept when serialized. */
    private final Kind kind;

    /** The message of the details, kept when serialized. */
    private final String reason;

    private transient ErrorDetails details;

    /**
     * An exception carrying {@code details}, whose text is its message.
     *
     * @param details why decoding failed
     */
    public CompressionException(final ErrorDetails details) {
        super(details.toString());
        this.kind = details.kind();
        this.reason = details.message();
        this.details = details;
    }

    /**
     * Restores the details from their kind and message; their cause is not serialized.
     *
     * @param input the serialized form
     * @throws IOException if the form cannot be read
     * @throws ClassNotFoundException if a class in the form cannot be found
     */
    @Serial
    private void readObject(final ObjectInputStream input) throws IOException, ClassNotFoundException {
        input.defaultReadObject();
        details = new ErrorDetails(kind, reason);
    }

    /**
     * Why decoding failed.
     *
     * @return the details
     */
    public ErrorDetails details() {
        return details;
    }
}
