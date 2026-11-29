package org.libdbm.compress;

/** The default decode limits. */
public final class Limits {

    /** The default cap on decompressed output: 256MB. */
    public static final long DEFAULT = 256L * 1024 * 1024;

    /** The default cap on compressed input a stream decoder buffers while it waits for a whole block: 64MB. */
    public static final long BUFFER = 64L * 1024 * 1024;

    /** No cap on decompressed output. For trusted input only. */
    public static final long UNLIMITED = Long.MAX_VALUE;

    private Limits() {
    }
}
