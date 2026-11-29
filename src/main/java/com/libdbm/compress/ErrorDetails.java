package com.libdbm.compress;

import java.util.Objects;

/**
 * Why a decode failed: its {@code kind}, a human-readable {@code message}, and the underlying {@code cause}, if any.
 * Two details are equal when their kind and message are, whatever their causes.
 *
 * @param kind what kind of failure
 * @param message why it failed
 * @param cause the underlying cause, or null
 */
public record ErrorDetails(Kind kind, String message, Object cause) {

    /**
     * Details of {@code kind} described by {@code message}, with no cause.
     *
     * @param kind the category of failure
     * @param message a human-readable reason for the failure
     */
    public ErrorDetails(final Kind kind, final String message) {
        this(kind, message, null);
    }

    /**
     * Whether {@code other} is details of the same kind and message; the cause is left out.
     *
     * @param other the object to compare against
     * @return whether the two are equal
     */
    @Override
    public boolean equals(final Object other) {
        return other instanceof ErrorDetails details && kind == details.kind
                && Objects.equals(message, details.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, message);
    }

    @Override
    public String toString() {
        return kind + ": " + message;
    }
}
