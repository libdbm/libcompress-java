package com.libdbm.compress.internal;

/** Argument checks shared by the options records, which reject at construction what their codecs reject. */
public final class Checks {

    private Checks() {
    }

    /**
     * Requires {@code min <= value <= max}.
     *
     * @param value the value
     * @param min the smallest allowed value
     * @param max the largest allowed value
     * @param name the parameter name, for the message
     * @return {@code value}
     */
    public static int range(final int value, final int min, final int max, final String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    title(name) + " must be between " + min + " and " + max + ": " + value);
        }
        return value;
    }

    /**
     * Requires {@code value > 0}.
     *
     * @param value the value
     * @param name the parameter name, for the message
     * @return {@code value}
     */
    public static long positive(final long value, final String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(title(name) + " must be positive: " + value);
        }
        return value;
    }

    /**
     * Requires {@code value >= 0}.
     *
     * @param value the value
     * @param name the parameter name, for the message
     * @return {@code value}
     */
    public static long natural(final long value, final String name) {
        if (value < 0) {
            throw new IllegalArgumentException(title(name) + " must not be negative: " + value);
        }
        return value;
    }

    /** {@code name} with its first letter in upper case, to start a message. */
    private static String title(final String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
