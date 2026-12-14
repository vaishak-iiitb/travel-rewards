package com.travelrewards.rewards.messaging;

import org.apache.kafka.clients.consumer.ConsumerRecord;

/**
 * Test seam: called after a record's effect has committed but before its
 * offset is acknowledged. A test bean that throws here simulates a crash in
 * that window, the one where at-least-once delivery would double-apply
 * without consumer idempotency. There is no production implementation.
 */
@FunctionalInterface
public interface ConsumerFaultInjector {
    void afterEffectBeforeAck(ConsumerRecord<String, String> record);
}
