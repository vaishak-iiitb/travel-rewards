package com.travelrewards.commons.outbox;

/**
 * Sends one outbox row to the broker and returns only once the broker has
 * acknowledged it (a synchronous send). Throwing means "not sent". The Kafka
 * implementation lives in each service, so this library stays free of Kafka.
 */
@FunctionalInterface
public interface OutboxSender {
    void send(OutboxRow row) throws Exception;
}
