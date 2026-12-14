package com.travelrewards.rewards.messaging;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.events.validation.EventSchemaValidator;
import com.travelrewards.events.validation.SchemaValidationException;
import com.travelrewards.rewards.txn.CardTransactionEventHandler;
import com.travelrewards.rewards.txn.HandlingOutcome;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns one Kafka record into exactly one disposition: done (APPLIED or
 * DUPLICATE), retried, or dead-lettered. When {@link #process} returns, the
 * record is safe to acknowledge. When it throws, the record must NOT be
 * acknowledged (routing itself failed), and the container redelivers it.
 *
 * <p>The ADR-14 error ladder:
 * <ol>
 *   <li>Parse and schema-check. Failure is POISON, which goes to the DLQ (retrying cannot fix bytes).</li>
 *   <li>{@link CardTransactionEventHandler#handle}: dedupe and effect in ONE DB transaction.</li>
 *   <li>Unknown event type ({@link IllegalArgumentException}) is POISON.</li>
 *   <li>Any other exception is treated as transient: retry in this thread with
 *       backoff and jitter, then move to a retry topic.</li>
 *   <li>OUT_OF_ORDER goes to a retry topic; ILLEGAL goes to the DLQ.</li>
 * </ol>
 */
public class CardTransactionProcessor {

    private static final Logger log = LoggerFactory.getLogger(CardTransactionProcessor.class);
    private static final TypeReference<EventEnvelope<CardTransactionPayload>> ENVELOPE_TYPE = new TypeReference<>() {};

    /** Sleeps between in-process attempts. A seam so unit tests need not wait. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final CardTransactionEventHandler handler;
    private final FailureRouter router;
    private final ConsumerMetrics metrics;
    private final Backoff backoff;
    private final int inProcessAttempts;
    private final Sleeper sleeper;

    public CardTransactionProcessor(CardTransactionEventHandler handler, FailureRouter router, ConsumerMetrics metrics,
                                    Backoff backoff, int inProcessAttempts, Sleeper sleeper) {
        this.handler = handler;
        this.router = router;
        this.metrics = metrics;
        this.backoff = backoff;
        this.inProcessAttempts = inProcessAttempts;
        this.sleeper = sleeper;
    }

    public void process(ConsumerRecord<String, String> record) {
        EventEnvelope<CardTransactionPayload> envelope;
        try {
            envelope = parse(record.value());
        } catch (RuntimeException e) {
            router.route(record, FailureKind.POISON, e.getMessage(), e);
            return;
        }

        for (int attempt = 1; ; attempt++) {
            HandlingOutcome outcome;
            try {
                outcome = handler.handle(envelope);
            } catch (IllegalArgumentException e) {
                router.route(record, FailureKind.POISON, e.getMessage(), e);
                return;
            } catch (RuntimeException e) {
                if (attempt >= inProcessAttempts) {
                    router.route(record, FailureKind.TRANSIENT, e.getMessage(), e);
                    return;
                }
                long delay = backoff.delayMillis(attempt);
                log.warn("Transient failure on {}-{}@{} (attempt {}/{}), retrying in {} ms: {}", record.topic(),
                        record.partition(), record.offset(), attempt, inProcessAttempts, delay, e.toString());
                metrics.inProcessRetry();
                sleep(delay);
                continue;
            }

            switch (outcome.result()) {
                case APPLIED -> metrics.outcome(record.topic(), "applied");
                case DUPLICATE -> metrics.outcome(record.topic(), "duplicate");
                case OUT_OF_ORDER -> router.route(record, FailureKind.OUT_OF_ORDER,
                        envelope.eventType() + " arrived before its prerequisite", null);
                case ILLEGAL -> router.route(record, FailureKind.ILLEGAL_TRANSITION,
                        envelope.eventType() + " is not legal in the transaction's current state", null);
            }
            return;
        }
    }

    static EventEnvelope<CardTransactionPayload> parse(String json) {
        if (json == null) {
            throw new SchemaValidationException(java.util.List.of("record value is null"));
        }
        EventSchemaValidator.validateEnvelope(json);
        try {
            JsonNode tree = EventJsonMapper.INSTANCE.readTree(json);
            EventSchemaValidator.validateCardTransactionPayload(tree.get("payload").toString());
            return EventJsonMapper.INSTANCE.convertValue(tree, ENVELOPE_TYPE);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new SchemaValidationException(java.util.List.of("invalid JSON: " + e.getOriginalMessage()));
        }
    }

    private void sleep(long millis) {
        try {
            sleeper.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during backoff", e);
        }
    }
}
