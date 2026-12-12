package com.travelrewards.payment.chaos;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * Failure injection knobs. Probabilities are 0.0-1.0. All zero = a well-behaved gateway.
 *
 * @param latencyMs           added before every request is handled
 * @param errorPct            503 GATEWAY_UNAVAILABLE before any effect (safe to retry)
 * @param declinePct          an authorization is declined (generic_decline); stored and replayed like a real decline
 * @param dropResponsePct     the effect commits, then the response is held for {@code dropResponseHoldMs}:
 *                            a client with a shorter read timeout cannot tell whether it happened
 * @param dropResponseHoldMs  how long a dropped response is held
 * @param duplicateWebhookPct a webhook is delivered twice (same event id)
 * @param seed                seeds the RNG; the same seed and request sequence gives the same outcomes
 */
public record ChaosSettings(
        @Min(0) @Max(30_000) long latencyMs,
        @DecimalMin("0.0") @DecimalMax("1.0") double errorPct,
        @DecimalMin("0.0") @DecimalMax("1.0") double declinePct,
        @DecimalMin("0.0") @DecimalMax("1.0") double dropResponsePct,
        @Min(0) @Max(60_000) long dropResponseHoldMs,
        @DecimalMin("0.0") @DecimalMax("1.0") double duplicateWebhookPct,
        long seed) {

    public static ChaosSettings off() {
        return new ChaosSettings(0, 0, 0, 0, 5_000, 0, 0);
    }
}
