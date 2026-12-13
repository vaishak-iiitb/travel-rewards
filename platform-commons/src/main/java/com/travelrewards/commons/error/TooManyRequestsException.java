package com.travelrewards.commons.error;

import java.time.Duration;
import java.util.Optional;

/**
 * A business limit over time was reached (for example a velocity rule): 429, with {@code Retry-After}
 * when it is known when the request would be accepted. Request-rate limiting is not this: the
 * {@code RateLimitFilter} answers those before the request reaches a controller.
 */
public class TooManyRequestsException extends DomainException {

    private final Duration retryAfter;

    public TooManyRequestsException(String errorCode, String message, Duration retryAfter) {
        super(errorCode, message);
        this.retryAfter = retryAfter;
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }
}
