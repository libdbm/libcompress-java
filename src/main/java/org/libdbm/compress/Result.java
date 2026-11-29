package org.libdbm.compress;

import java.util.function.Function;

/**
 * The outcome of an operation that can fail in an expected way: {@link Ok} with a value, or {@link Err} with an
 * error (in this library, an {@link ErrorDetails}). Decoding returns a {@code Result<T, ErrorDetails>} for malformed
 * input, a size limit or an unsupported feature; only programming errors throw.
 *
 * <p>It is sealed, so a {@code switch} over it must handle both cases:
 *
 * <pre>{@code
 * switch (codec.decompress(page, size)) {
 *   case Ok(var bytes) -> consume(bytes);
 *   case Err(var error) -> reject(error.kind(), error.message());
 * }
 * }</pre>
 *
 * @param <T> the value type
 * @param <E> the error type
 */
public sealed interface Result<T, E> permits Ok, Err {

    /**
     * A successful result holding {@code value}.
     *
     * @param <T> the value type
     * @param <E> the error type
     * @param value the Ok value
     * @return an {@link Ok} holding {@code value}
     */
    static <T, E> Result<T, E> ok(final T value) {
        return new Ok<>(value);
    }

    /**
     * A failed result holding {@code error}.
     *
     * @param <T> the value type the result would have held
     * @param <E> the error type
     * @param error the error the {@link Err} carries
     * @return an {@link Err} holding {@code error}
     */
    static <T, E> Result<T, E> err(final E error) {
        return new Err<>(error);
    }

    /**
     * A failed result of {@code kind} described by {@code message}.
     *
     * @param <T> the value type the result would have held
     * @param kind the category of failure the {@link ErrorDetails} carries
     * @param message a human-readable reason for the failure
     * @return an {@link Err} of {@code kind} with no cause
     */
    static <T> Result<T, ErrorDetails> fail(final Kind kind, final String message) {
        return new Err<>(new ErrorDetails(kind, message, null));
    }

    /**
     * This {@link Err} as a result of any value type: how a caller propagates a failure it does not handle, as in
     * {@code if (!(result instanceof Ok<T, E>(var value))) return result.cast();}. Throws
     * {@link IllegalStateException} for an {@link Ok}.
     *
     * @param <U> the value type of the returned result
     * @return an {@link Err} holding this result's error
     */
    <U> Result<U, E> cast();

    /**
     * Whether this is an {@link Ok}.
     *
     * @return true for an {@link Ok}, false for an {@link Err}
     */
    boolean ok();

    /**
     * This result with {@code transform} applied to an {@link Ok} value; an {@link Err} passes through.
     *
     * @param <U> the value type after the transform
     * @param transform the function applied to the Ok value; not called for an {@link Err}
     * @return an {@link Ok} of the transformed value, or this result's {@link Err}
     */
    <U> Result<U, E> map(Function<? super T, ? extends U> transform);

    /**
     * This result's value fed to {@code next}; an {@link Err} passes through without calling it.
     *
     * @param <U> the value type of the result {@code next} returns
     * @param next the fallible step to run on the Ok value
     * @return the result of {@code next}, or this result's {@link Err}
     */
    <U> Result<U, E> then(Function<? super T, Result<U, E>> next);

    /**
     * The {@link Ok} value, or {@code fallback} for an {@link Err}.
     *
     * @param fallback the value returned for an {@link Err}; may be null
     * @return the Ok value, or {@code fallback}
     */
    T or(T fallback);

    /**
     * The {@link Ok} value. Throws {@link IllegalStateException} for an {@link Err}: only for tests and for code that
     * has already established the result is {@link Ok}.
     *
     * @return the Ok value
     */
    T value();

    /**
     * The {@link Err} error. Throws {@link IllegalStateException} for an {@link Ok}: only for tests and for code that
     * has already established the result is {@link Err}.
     *
     * @return the error the {@link Err} holds
     */
    E error();
}
