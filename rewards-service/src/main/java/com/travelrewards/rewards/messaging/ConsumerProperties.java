package com.travelrewards.rewards.messaging;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Tuning for the card-transaction consumer (ADR-14). The defaults are the
 * production values; tests shrink the delays.
 *
 * @param retry5sDelay          delay before a message on the 5s retry topic is processed
 * @param retry1mDelay          delay before a message on the 1m retry topic is processed
 * @param maxRetryAttempts      retry-topic hops before a message goes to the DLQ (1 on 5s, the rest on 1m)
 * @param inProcessAttempts     attempts in the listener thread before a transient failure moves to a retry topic
 * @param inProcessBaseBackoff  base for exponential in-process backoff (with jitter)
 * @param inProcessMaxBackoff   cap for one in-process backoff sleep
 */
@ConfigurationProperties("rewards.consumer")
public record ConsumerProperties(
        @DefaultValue("5s") Duration retry5sDelay,
        @DefaultValue("1m") Duration retry1mDelay,
        @DefaultValue("4") int maxRetryAttempts,
        @DefaultValue("3") int inProcessAttempts,
        @DefaultValue("200ms") Duration inProcessBaseBackoff,
        @DefaultValue("2s") Duration inProcessMaxBackoff) {
}
