package com.travelrewards.commons.idempotency;

/**
 * Result of {@link IdempotencyService#begin}, implementing the 6-rule
 * Stripe-style idempotency behaviour from ADR-20. Callers (a controller, or
 * later a saga step) pattern-match on this sealed type and must handle every
 * case - the compiler enforces it, which is the point of using a sealed
 * interface + records here instead of an enum with side fields.
 */
public sealed interface IdempotencyOutcome {

    /** No prior record (or a stale one this call just claimed): run the business logic, then call {@code complete}. */
    record Proceed() implements IdempotencyOutcome {}

    /** A completed call with the same key and the same request hash already ran: replay its stored response verbatim. Do not re-run business logic. */
    record Replay(int responseStatus, String responseBodyJson) implements IdempotencyOutcome {}

    /** Same key is currently mid-flight (another request, or a crashed one that never completed): caller should return 409. */
    record InProgress() implements IdempotencyOutcome {}

    /** Same key was reused with a different request payload: caller should return 422. */
    record PayloadMismatch() implements IdempotencyOutcome {}
}
