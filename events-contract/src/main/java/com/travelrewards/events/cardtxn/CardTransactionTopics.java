package com.travelrewards.events.cardtxn;

/**
 * Topic names for card-transaction events (ADR-12, ADR-14). They live in the
 * contract module because both the producer (spend-simulator) and the consumer
 * (rewards-service) need them, and neither may depend on the other.
 */
public final class CardTransactionTopics {
    /** Main topic, keyed by card_id, 6 partitions. */
    public static final String MAIN = "card.transactions.v1";
    /** First non-blocking retry tier (~5s delay). */
    public static final String RETRY_5S = "card.transactions.retry.5s";
    /** Second retry tier (~1m delay), retried until the attempt limit, then DLQ. */
    public static final String RETRY_1M = "card.transactions.retry.1m";
    /** Dead-letter topic, 1 partition. */
    public static final String DLQ = "card.transactions.dlq";

    public static final int MAIN_PARTITIONS = 6;
    public static final int DLQ_PARTITIONS = 1;

    private CardTransactionTopics() {}
}
