package com.travelrewards.rewards.messaging;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Consumer counters, exported via Micrometer (Prometheus in S24):
 * <ul>
 *   <li>{@code rewards.consumer.messages{topic, outcome}} with outcome
 *       applied | duplicate | retried | dead_lettered | deferred</li>
 *   <li>{@code rewards.consumer.inprocess.retries} - in-thread retries of transient failures</li>
 * </ul>
 * Consumer lag is exported by the Kafka client's own metrics, which Spring Boot binds to Micrometer.
 */
public class ConsumerMetrics {

    private final MeterRegistry registry;

    public ConsumerMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void outcome(String topic, String outcome) {
        Counter.builder("rewards.consumer.messages")
                .tag("topic", topic)
                .tag("outcome", outcome)
                .register(registry)
                .increment();
    }

    public void inProcessRetry() {
        registry.counter("rewards.consumer.inprocess.retries").increment();
    }

    /** Sum over all topics, for tests and the replay tool's summary. */
    public double count(String outcome) {
        return registry.find("rewards.consumer.messages").tag("outcome", outcome).counters().stream()
                .mapToDouble(Counter::count).sum();
    }
}
