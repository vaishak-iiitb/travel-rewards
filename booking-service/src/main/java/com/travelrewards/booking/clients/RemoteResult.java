package com.travelrewards.booking.clients;

/**
 * The outcome of one call to another service, after in-line retries, classified the way the saga
 * needs it (ADR-16, ADR-23):
 * <ul>
 *   <li>{@link Ok}: it happened (2xx, or a business answer such as a declined payment);</li>
 *   <li>{@link Rejected}: it definitively did not happen and retrying will not change that (4xx);</li>
 *   <li>{@link Unavailable}: unknown or not attempted (timeout, 5xx, connection refused, circuit
 *       open, bulkhead full). {@code maybeExecuted} is false only when the request provably never
 *       reached the other side.</li>
 * </ul>
 */
public sealed interface RemoteResult<T> {

    record Ok<T>(T value) implements RemoteResult<T> {}

    record Rejected<T>(int status, String errorCode, String detail) implements RemoteResult<T> {}

    record Unavailable<T>(String reason, boolean maybeExecuted) implements RemoteResult<T> {}
}
