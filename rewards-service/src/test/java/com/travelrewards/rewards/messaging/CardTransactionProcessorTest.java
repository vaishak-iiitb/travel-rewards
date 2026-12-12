package com.travelrewards.rewards.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.events.cardtxn.CardTransactionTopics;
import com.travelrewards.events.validation.SchemaValidationException;
import com.travelrewards.rewards.txn.CardTransactionEventHandler;
import com.travelrewards.rewards.txn.HandlingOutcome;
import com.travelrewards.rewards.txn.TransitionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;

/** Every branch of the ADR-14 error ladder, with the handler and router mocked and no real sleeping. */
class CardTransactionProcessorTest {

    CardTransactionEventHandler handler;
    FailureRouter router;
    ConsumerMetrics metrics;
    List<Long> sleeps;
    CardTransactionProcessor processor;

    @BeforeEach
    void setUp() {
        handler = mock(CardTransactionEventHandler.class);
        router = mock(FailureRouter.class);
        metrics = new ConsumerMetrics(new SimpleMeterRegistry());
        sleeps = new ArrayList<>();
        Backoff backoff = new Backoff(Duration.ofMillis(100), Duration.ofSeconds(1), new Random(1));
        processor = new CardTransactionProcessor(handler, router, metrics, backoff, 3, sleeps::add);
    }

    @Test
    void appliedIsCountedAndNotRouted() {
        when(handler.handle(any())).thenReturn(HandlingOutcome.of(TransitionResult.APPLIED));
        processor.process(record(validJson(CardTransactionEventTypes.AUTHORIZED)));
        assertThat(metrics.count("applied")).isEqualTo(1);
        verify(router, never()).route(any(), any(), any(), any());
    }

    @Test
    void duplicateIsCountedAndNotRouted() {
        when(handler.handle(any())).thenReturn(HandlingOutcome.of(TransitionResult.DUPLICATE));
        processor.process(record(validJson(CardTransactionEventTypes.CLEARED)));
        assertThat(metrics.count("duplicate")).isEqualTo(1);
        verify(router, never()).route(any(), any(), any(), any());
    }

    @Test
    void outOfOrderGoesToRetry() {
        when(handler.handle(any())).thenReturn(HandlingOutcome.of(TransitionResult.OUT_OF_ORDER));
        ConsumerRecord<String, String> record = record(validJson(CardTransactionEventTypes.CLEARED));
        processor.process(record);
        verify(router).route(eq(record), eq(FailureKind.OUT_OF_ORDER), anyString(), isNull());
    }

    @Test
    void illegalGoesToDlqKind() {
        when(handler.handle(any())).thenReturn(HandlingOutcome.of(TransitionResult.ILLEGAL));
        ConsumerRecord<String, String> record = record(validJson(CardTransactionEventTypes.CLEARED));
        processor.process(record);
        verify(router).route(eq(record), eq(FailureKind.ILLEGAL_TRANSITION), anyString(), isNull());
    }

    @Test
    void unparseableJsonIsPoisonAndNeverReachesTheHandler() {
        ConsumerRecord<String, String> record = record("{not json");
        processor.process(record);
        verify(router).route(eq(record), eq(FailureKind.POISON), any(), any(SchemaValidationException.class));
        verify(handler, never()).handle(any());
    }

    @Test
    void schemaViolationIsPoison() {
        ConsumerRecord<String, String> record = record(validJson(CardTransactionEventTypes.CLEARED).replace("\"amount_paise\":20000", "\"amount_paise\":0"));
        processor.process(record);
        verify(router).route(eq(record), eq(FailureKind.POISON), any(), any(SchemaValidationException.class));
        verify(handler, never()).handle(any());
    }

    @Test
    void nullValueIsPoison() {
        ConsumerRecord<String, String> record = record(null);
        processor.process(record);
        verify(router).route(eq(record), eq(FailureKind.POISON), any(), any());
    }

    @Test
    void unknownEventTypeIsPoison() {
        IllegalArgumentException unknown = new IllegalArgumentException("unknown event type");
        when(handler.handle(any())).thenThrow(unknown);
        ConsumerRecord<String, String> record = record(validJson("card.transaction.teleported"));
        processor.process(record);
        verify(router).route(record, FailureKind.POISON, "unknown event type", unknown);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void transientFailureIsRetriedInProcessWithBackoffThenSucceeds() {
        when(handler.handle(any()))
                .thenThrow(new CannotAcquireLockException("deadlock"))
                .thenThrow(new CannotAcquireLockException("deadlock"))
                .thenReturn(HandlingOutcome.of(TransitionResult.APPLIED));
        processor.process(record(validJson(CardTransactionEventTypes.CLEARED)));
        verify(handler, times(3)).handle(any());
        assertThat(sleeps).hasSize(2);
        assertThat(sleeps.get(0)).isBetween(50L, 100L);
        assertThat(sleeps.get(1)).isBetween(100L, 200L);
        assertThat(metrics.count("applied")).isEqualTo(1);
        verify(router, never()).route(any(), any(), any(), any());
    }

    @Test
    void transientFailureThatOutlastsInProcessRetriesGoesToRetryTopic() {
        CannotAcquireLockException error = new CannotAcquireLockException("db down");
        when(handler.handle(any())).thenThrow(error);
        ConsumerRecord<String, String> record = record(validJson(CardTransactionEventTypes.CLEARED));
        processor.process(record);
        verify(handler, times(3)).handle(any());
        assertThat(sleeps).hasSize(2);
        verify(router).route(record, FailureKind.TRANSIENT, "db down", error);
    }

    static ConsumerRecord<String, String> record(String value) {
        return new ConsumerRecord<>(CardTransactionTopics.MAIN, 0, 42L, "card-key", value);
    }

    static String validJson(String eventType) {
        UUID card = UUID.randomUUID();
        CardTransactionPayload payload = new CardTransactionPayload("ext-" + UUID.randomUUID(), card, UUID.randomUUID(),
                "IndiGo", "3000", "AIRLINE", 20_000L, "INR");
        EventEnvelope<CardTransactionPayload> envelope = new EventEnvelope<>(UUID.randomUUID(), eventType, 1,
                Instant.parse("2026-06-15T00:00:00Z"), "card_transaction", card.toString(), null, null, "test", payload);
        try {
            return EventJsonMapper.INSTANCE.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
