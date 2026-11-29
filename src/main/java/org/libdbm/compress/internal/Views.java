package org.libdbm.compress.internal;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * Little-endian views of {@code byte[]} as 16, 32 and 64-bit values, the loads and stores every codec's hot loops
 * use. Each is a {@code static final} field, so the JIT treats it as a constant wherever it is read.
 */
public final class Views {

    /** {@code byte[]} as little-endian {@code short} values. */
    public static final VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    /** {@code byte[]} as little-endian {@code int} values. */
    public static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);

    /** {@code byte[]} as little-endian {@code long} values. */
    public static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private Views() {
    }
}
