/**
 * The codec API: {@link org.libdbm.compress.Codec} for whole arrays and streams, {@link org.libdbm.compress.Compressor}
 * and {@link org.libdbm.compress.Decompressor} for reusable instances over caller arrays, and
 * {@link org.libdbm.compress.Codecs} to create a codec by {@link org.libdbm.compress.CodecType}.
 *
 * <p>Decoding returns a {@link org.libdbm.compress.Result}: an {@link org.libdbm.compress.Ok} with the output, or an
 * {@link org.libdbm.compress.Err} whose {@link org.libdbm.compress.ErrorDetails} gives the
 * {@link org.libdbm.compress.Kind} of failure. Malformed input, an output above the decode limit and an unsupported
 * feature are all returned this way; only programming errors, such as a bad offset, throw. Streams report the same
 * failures as a {@link org.libdbm.compress.CompressionException}.
 */
package org.libdbm.compress;
