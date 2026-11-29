/**
 * LZ4 as {@link org.libdbm.compress.lz4.LZ4Codec}, in the frame, raw-block (Parquet {@code LZ4_RAW}) and Hadoop
 * (Parquet {@code LZ4}) formats: level 1 is the fast encoder, levels 2-9 the high-compression one.
 */
package org.libdbm.compress.lz4;
