package com.libdbm.compress.brotli.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The insert and copy length codes the encoder looks up. */
class EmitterTests {

    @Test
    void testLengthCodesEqualTheTableScan() {
        for (var value = 0; value < 1 << 17; value++) {
            assertEquals(Emitter.scan(Tables.INSERT_BASE, value), Emitter.insert(value), "insert " + value);
            if (value >= 2) {
                assertEquals(Emitter.scan(Tables.COPY_BASE, value), Emitter.copy(value), "copy " + value);
            }
        }
    }
}
