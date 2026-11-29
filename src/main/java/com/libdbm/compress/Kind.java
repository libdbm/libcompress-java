package com.libdbm.compress;

import java.util.Locale;

/** What kind of expected decode failure an {@link ErrorDetails} reports. */
public enum Kind {
    /**
     * The input is malformed: a bad header or block, a checksum or trailer mismatch, or output whose length differs
     * from the expected size.
     */
    FORMAT,

    /**
     * Decoding would exceed a limit: the configured output limit, the expected size, the caller's output capacity, or
     * a stream's buffer limit. The message names the limit in bytes.
     */
    LIMIT,

    /**
     * The input is well formed but uses a feature this library does not implement: a Zstd or LZ4 dictionary, the
     * legacy LZ4 frame, or the large-window Brotli extension.
     */
    UNSUPPORTED;

    /** The lower-case name, as it appears in messages. */
    @Override
    public String toString() {
        return name().toLowerCase(Locale.ROOT);
    }
}
