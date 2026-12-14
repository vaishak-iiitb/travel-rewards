package com.travelrewards.rewards.messaging;

import com.travelrewards.events.cardtxn.CardTransactionTopics;
import java.time.Clock;
import java.time.Duration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;

/**
 * The three listeners for card-transaction events. Each topic has its own
 * listener container, and so its own consumer, so a delayed record on a retry
 * topic pauses only that retry topic, never the main topic.
 *
 * <p>Offsets are committed manually ({@code ack-mode: manual},
 * {@code enable-auto-commit: false}) and only after the record's DB
 * transaction has committed or it has been routed to a retry topic or the DLQ.
 */
public class CardTransactionListener {

    private static final long MAX_PAUSE_MILLIS = 60_000;

    private final CardTransactionProcessor processor;
    private final Clock clock;
    private final ConsumerMetrics metrics;
    private final ObjectProvider<ConsumerFaultInjector> faultInjector;

    public CardTransactionListener(CardTransactionProcessor processor, Clock clock, ConsumerMetrics metrics,
                                   ObjectProvider<ConsumerFaultInjector> faultInjector) {
        this.processor = processor;
        this.clock = clock;
        this.metrics = metrics;
        this.faultInjector = faultInjector;
    }

    @KafkaListener(id = "card-txn-main", topics = CardTransactionTopics.MAIN,
            concurrency = "${rewards.consumer.main-concurrency:3}",
            autoStartup = "${rewards.consumer.listeners-enabled:true}")
    public void onMain(ConsumerRecord<String, String> record, Acknowledgment ack) {
        handle(record, ack);
    }

    @KafkaListener(id = "card-txn-retry-5s", topics = CardTransactionTopics.RETRY_5S,
            autoStartup = "${rewards.consumer.listeners-enabled:true}")
    public void onRetry5s(ConsumerRecord<String, String> record, Acknowledgment ack) {
        if (deferIfNotDue(record, ack)) {
            return;
        }
        handle(record, ack);
    }

    @KafkaListener(id = "card-txn-retry-1m", topics = CardTransactionTopics.RETRY_1M,
            autoStartup = "${rewards.consumer.listeners-enabled:true}")
    public void onRetry1m(ConsumerRecord<String, String> record, Acknowledgment ack) {
        if (deferIfNotDue(record, ack)) {
            return;
        }
        handle(record, ack);
    }

    private void handle(ConsumerRecord<String, String> record, Acknowledgment ack) {
        processor.process(record);
        ConsumerFaultInjector injector = faultInjector.getIfAvailable();
        if (injector != null) {
            injector.afterEffectBeforeAck(record);
        }
        ack.acknowledge();
    }

    /**
     * Retry topics hold records in the order they failed, so if the head
     * record is not due yet, nothing behind it is either. nack(sleep) re-seeks
     * to this record and pauses the partition without blocking the poll
     * loop, so the consumer is not kicked out of the group for exceeding
     * max.poll.interval.ms.
     */
    private boolean deferIfNotDue(ConsumerRecord<String, String> record, Acknowledgment ack) {
        long notBefore = RetryHeaders.getLong(record.headers(), RetryHeaders.NOT_BEFORE, 0L);
        long wait = notBefore - clock.millis();
        if (wait <= 0) {
            return false;
        }
        metrics.outcome(record.topic(), "deferred");
        ack.nack(Duration.ofMillis(Math.min(wait, MAX_PAUSE_MILLIS)));
        return true;
    }
}
