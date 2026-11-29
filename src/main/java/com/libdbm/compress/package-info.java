/**
 * The codec API: {@link com.libdbm.compress.Codec} for whole arrays and streams, {@link com.libdbm.compress.Compressor}
 * and {@link com.libdbm.compress.Decompressor} for reusable instances over caller arrays, and
 * {@link com.libdbm.compress.Codecs} to create a codec by {@link com.libdbm.compress.CodecType}.
 *
 * <p>Decoding returns a {@link com.libdbm.compress.Result}: an {@link com.libdbm.compress.Ok} with the output, or an
 * {@link com.libdbm.compress.Err} whose {@link com.libdbm.compress.ErrorDetails} gives the
 * {@link com.libdbm.compress.Kind} of failure. Malformed input, an output above the decode limit and an unsupported
 * feature are all returned this way; only programming errors, such as a bad offset, throw. Streams report the same
 * failures as a {@link com.libdbm.compress.CompressionException}.
 */
package com.libdbm.compress;
