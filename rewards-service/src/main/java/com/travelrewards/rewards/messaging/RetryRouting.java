package com.travelrewards.rewards.messaging;

import com.travelrewards.events.cardtxn.CardTransactionTopics;

/**
 * Pure decision: where does a failed record go next? (ADR-14)
 * <ul>
 *   <li>Non-retryable failures go straight to the DLQ.</li>
 *   <li>Retryable failures climb the ladder: the first hop goes to the 5s topic,
 *       later hops to the 1m topic, and after {@code maxRetryAttempts} hops, to the DLQ.</li>
 * </ul>
 * Retry topics are non-blocking: the main partition moves on immediately, so
 * one slow or out-of-order record never holds up other cards (no head-of-line blocking).
 */
public final class RetryRouting {

    /**
     * @param topic         destination topic
     * @param attempts      retry hops including this one (unchanged for the DLQ)
     * @param notBeforeMillis epoch millis before which the destination must not process it (0 for the DLQ)
     */
    public record Route(String topic, int attempts, long notBeforeMillis) {
        public boolean deadLetter() {
            return CardTransactionTopics.DLQ.equals(topic);
        }
    }

    private RetryRouting() {}

    public static Route next(FailureKind kind, int previousAttempts, long nowMillis, ConsumerProperties props) {
        if (!kind.retryable()) {
            return new Route(CardTransactionTopics.DLQ, previousAttempts, 0L);
        }
        int attempt = previousAttempts + 1;
        if (attempt > props.maxRetryAttempts()) {
            return new Route(CardTransactionTopics.DLQ, previousAttempts, 0L);
        }
        if (attempt == 1) {
            return new Route(CardTransactionTopics.RETRY_5S, attempt, nowMillis + props.retry5sDelay().toMillis());
        }
        return new Route(CardTransactionTopics.RETRY_1M, attempt, nowMillis + props.retry1mDelay().toMillis());
    }
}
