package com.travelrewards.rewards.messaging;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Sends a failed record to its next retry topic or to the DLQ, with headers
 * that say why (ADR-14). The send is synchronous: the caller acknowledges the
 * original offset only after the broker has accepted the copy, so a crash in
 * between means the record is consumed again (and possibly routed twice),
 * never lost. Duplicates are harmless because processing is idempotent.
 */
public class FailureRouter {

    private static final Logger log = LoggerFactory.getLogger(FailureRouter.class);
    private static final int MAX_STACKTRACE_CHARS = 4_000;
    private static final int MAX_MESSAGE_CHARS = 1_000;

    private final KafkaTemplate<String, String> kafka;
    private final Clock clock;
    private final ConsumerProperties props;
    private final ConsumerMetrics metrics;

    public FailureRouter(KafkaTemplate<String, String> kafka, Clock clock, ConsumerProperties props, ConsumerMetrics metrics) {
        this.kafka = kafka;
        this.clock = clock;
        this.props = props;
        this.metrics = metrics;
    }

    public RetryRouting.Route route(ConsumerRecord<String, String> record, FailureKind kind, String message, Throwable error) {
        int previousAttempts = RetryHeaders.getInt(record.headers(), RetryHeaders.ATTEMPTS, 0);
        RetryRouting.Route route = RetryRouting.next(kind, previousAttempts, clock.millis(), props);

        ProducerRecord<String, String> out = new ProducerRecord<>(route.topic(), record.key(), record.value());
        Headers headers = out.headers();
        String originalTopic = RetryHeaders.get(record.headers(), RetryHeaders.ORIGINAL_TOPIC);
        if (originalTopic == null) {
            // First failure: this record IS the original.
            headers.add(RetryHeaders.ORIGINAL_TOPIC, RetryHeaders.bytes(record.topic()));
            headers.add(RetryHeaders.ORIGINAL_PARTITION, RetryHeaders.bytes(record.partition()));
            headers.add(RetryHeaders.ORIGINAL_OFFSET, RetryHeaders.bytes(record.offset()));
        } else {
            // Already hopped through a retry topic: keep pointing at where it first arrived.
            headers.add(RetryHeaders.ORIGINAL_TOPIC, RetryHeaders.bytes(originalTopic));
            copy(record.headers(), headers, RetryHeaders.ORIGINAL_PARTITION);
            copy(record.headers(), headers, RetryHeaders.ORIGINAL_OFFSET);
        }
        headers.add(RetryHeaders.ATTEMPTS, RetryHeaders.bytes(route.attempts()));
        headers.add(RetryHeaders.ERROR_REASON, RetryHeaders.bytes(kind.name()));
        headers.add(RetryHeaders.FAILED_AT, RetryHeaders.bytes(clock.instant()));
        if (message != null) {
            headers.add(RetryHeaders.ERROR_MESSAGE, RetryHeaders.bytes(truncate(message, MAX_MESSAGE_CHARS)));
        }
        if (route.deadLetter()) {
            if (error != null) {
                headers.add(RetryHeaders.STACKTRACE, RetryHeaders.bytes(truncate(stackTrace(error), MAX_STACKTRACE_CHARS)));
            }
        } else {
            headers.add(RetryHeaders.NOT_BEFORE, RetryHeaders.bytes(route.notBeforeMillis()));
        }

        send(out);
        if (route.deadLetter()) {
            log.warn("Dead-lettered {}-{}@{} key={} reason={} message={}", record.topic(), record.partition(),
                    record.offset(), record.key(), kind, message);
        } else {
            log.info("Retrying {}-{}@{} key={} reason={} via {} (attempt {})", record.topic(), record.partition(),
                    record.offset(), record.key(), kind, route.topic(), route.attempts());
        }
        metrics.outcome(record.topic(), route.deadLetter() ? "dead_lettered" : "retried");
        return route;
    }

    private void send(ProducerRecord<String, String> out) {
        try {
            kafka.send(out).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while routing to " + out.topic(), e);
        } catch (ExecutionException | TimeoutException e) {
            // Not acknowledged: the container's error handler redelivers the original record.
            throw new IllegalStateException("Could not route record to " + out.topic(), e);
        }
    }

    private static void copy(Headers from, Headers to, String name) {
        String value = RetryHeaders.get(from, name);
        if (value != null) {
            to.add(name, RetryHeaders.bytes(value));
        }
    }

    private static String stackTrace(Throwable error) {
        StringWriter writer = new StringWriter();
        error.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
