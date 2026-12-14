package com.travelrewards.rewards.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.events.cardtxn.CardTransactionTopics;
import com.travelrewards.events.rewards.RewardsEventTypes;
import com.travelrewards.rewards.jobs.KafkaOutboxSender;
import com.travelrewards.rewards.txn.CardTransactionEventHandler;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * S10 end to end: real Kafka and real Postgres, the real Spring listener
 * containers, the real handler.
 *
 * <p>Expected coins come from the V003 seed rules at 2026-06-15 (see
 * CardTransactionEventHandlerTest): AIRLINE 20,000 paise = 10 coins, GROCERY 10,000 paise = 1 coin.
 *
 * <p><b>Barrier events.</b> To prove that N duplicates did NOT credit twice,
 * we must know they were all consumed. Each such test ends by sending a small
 * "sentinel" transaction with the same Kafka key (same partition, processed
 * strictly after the duplicates). Once the sentinel's coin shows up, every
 * earlier record on that partition has been handled.
 *
 * <p>The Kafka container is shared by every test in this class, so assertions
 * look for "my records" in the DLQ rather than counting the whole topic.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "rewards.consumer.retry5s-delay=300ms",
        "rewards.consumer.retry1m-delay=600ms",
        "rewards.consumer.max-retry-attempts=3",
        "rewards.consumer.in-process-base-backoff=10ms",
        "rewards.consumer.in-process-max-backoff=50ms",
        "spring.kafka.consumer.properties.metadata.max.age.ms=1000",
})
@Testcontainers
class CardTransactionConsumerIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    @DynamicPropertySource
    static void kafkaProps(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
    }

    /** Event ids whose first delivery should crash after the effect, before the ack. */
    static final Set<UUID> CRASH_ONCE = ConcurrentHashMap.newKeySet();
    static final AtomicInteger CRASHES = new AtomicInteger();

    @TestConfiguration
    static class TestConfig {
        /** A ticking clock anchored at 2026-06-15 so seed-rule amounts are stable and retry delays still elapse. */
        @Bean
        @Primary
        Clock testClock() {
            return Clock.offset(Clock.systemUTC(),
                    Duration.between(Instant.now(), Instant.parse("2026-06-15T00:00:00Z")));
        }

        @Bean
        ConsumerFaultInjector crashAfterEffect() {
            return record -> {
                UUID eventId = eventIdOf(record.value());
                if (eventId != null && CRASH_ONCE.remove(eventId)) {
                    CRASHES.incrementAndGet();
                    throw new IllegalStateException("simulated crash after commit, before ack: " + eventId);
                }
            };
        }
    }

    @Autowired KafkaTemplate<String, String> kafkaTemplate;
    @Autowired JdbcClient jdbc;
    @Autowired ConsumerMetrics metrics;
    @Autowired DlqReplayer dlqReplayer;

    final List<UUID> usersToCheck = new ArrayList<>();

    @AfterEach
    void walletMatchesLedgerForEveryUserTouched() {
        for (UUID user : usersToCheck) {
            assertThat(availablePlusReserved(user)).as("invariant 3 for %s", user).isEqualTo(ledgerBalance(user));
        }
    }

    // ---------------------------------------------------------------- tests

    @Test
    void theSameClearedMessageDeliveredFiveTimesCreditsOnce() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        send(txn.event(CardTransactionEventTypes.AUTHORIZED));
        String cleared = txn.event(CardTransactionEventTypes.CLEARED);
        for (int i = 0; i < 5; i++) {
            send(txn.cardKey(), cleared);
        }
        sendSentinel(txn);

        awaitCoins(txn.userId(), 11); // 10 from the txn + 1 from the sentinel
        assertThat(earnJournals(txn.externalTxnId())).isEqualTo(1);
        assertThat(processedRows(txn.eventIdOf(cleared))).isEqualTo(1);
    }

    @Test
    void aCrashAfterTheEffectButBeforeTheAckDoesNotDoubleCredit() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        send(txn.event(CardTransactionEventTypes.AUTHORIZED));
        String cleared = txn.event(CardTransactionEventTypes.CLEARED);
        int crashesBefore = CRASHES.get();
        CRASH_ONCE.add(txn.eventIdOf(cleared));
        send(txn.cardKey(), cleared);
        sendSentinel(txn);

        awaitCoins(txn.userId(), 11);
        assertThat(CRASHES.get()).as("the injected crash fired").isEqualTo(crashesBefore + 1);
        // The record was redelivered (offset never committed) and deduped: still one credit.
        assertThat(earnJournals(txn.externalTxnId())).isEqualTo(1);
    }

    @Test
    void aPoisonMessageGoesToTheDlqWithHeadersAndDoesNotBlockItsPartition() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        String garbage = "{this is not json " + UUID.randomUUID();
        send(txn.cardKey(), garbage); // same key, so same partition, as the valid events behind it
        send(txn.event(CardTransactionEventTypes.AUTHORIZED));
        send(txn.event(CardTransactionEventTypes.CLEARED));

        awaitCoins(txn.userId(), 10);
        ConsumerRecord<String, String> dead = awaitDlq(r -> garbage.equals(r.value()));
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ERROR_REASON)).isEqualTo("POISON");
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ORIGINAL_TOPIC)).isEqualTo(CardTransactionTopics.MAIN);
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ORIGINAL_OFFSET)).isNotNull();
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.STACKTRACE)).contains("SchemaValidationException");
        assertThat(dead.key()).isEqualTo(txn.cardKey());
    }

    @Test
    void anUnknownEventTypeIsPoison() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        String unknown = txn.event("card.transaction.teleported");
        send(txn.cardKey(), unknown);

        ConsumerRecord<String, String> dead = awaitDlq(r -> unknown.equals(r.value()));
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ERROR_REASON)).isEqualTo("POISON");
    }

    @Test
    void anOutOfOrderClearedIsRetriedFromTheRetryTopicThenApplied() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        double retriedBefore = metrics.count("retried");
        send(txn.event(CardTransactionEventTypes.CLEARED)); // before its AUTHORIZED
        awaitCount("retried", retriedBefore + 1);
        send(txn.event(CardTransactionEventTypes.AUTHORIZED));

        awaitCoins(txn.userId(), 10);
        assertThat(earnJournals(txn.externalTxnId())).isEqualTo(1);
    }

    @Test
    void anOutOfOrderEventThatNeverBecomesApplicableEndsInTheDlqAfterTheLastAttempt() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        String orphanCleared = txn.event(CardTransactionEventTypes.CLEARED); // its AUTHORIZED never comes
        send(txn.cardKey(), orphanCleared);

        ConsumerRecord<String, String> dead = awaitDlq(r -> orphanCleared.equals(r.value()));
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ERROR_REASON)).isEqualTo("OUT_OF_ORDER");
        assertThat(RetryHeaders.getInt(dead.headers(), RetryHeaders.ATTEMPTS, -1)).isEqualTo(3);
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ORIGINAL_TOPIC)).isEqualTo(CardTransactionTopics.MAIN);
    }

    @Test
    void anIllegalTransitionGoesToTheDlqAndEarnsNothing() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        send(txn.event(CardTransactionEventTypes.AUTHORIZED));
        send(txn.event(CardTransactionEventTypes.REVERSED));
        String cleared = txn.event(CardTransactionEventTypes.CLEARED);
        send(txn.cardKey(), cleared);

        ConsumerRecord<String, String> dead = awaitDlq(r -> cleared.equals(r.value()));
        assertThat(RetryHeaders.get(dead.headers(), RetryHeaders.ERROR_REASON)).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(earnJournals(txn.externalTxnId())).isZero();
    }

    @Test
    void replayingTheDlqSendsRecordsBackToTheMainTopicAndTheyApplyOnce() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        // Simulate two records that were dead-lettered (e.g. by a since-fixed bug).
        sendToDlq(txn.cardKey(), txn.event(CardTransactionEventTypes.AUTHORIZED));
        sendToDlq(txn.cardKey(), txn.event(CardTransactionEventTypes.CLEARED));

        DlqReplayer.Result first = dlqReplayer.replayAll(Duration.ofMillis(500));
        assertThat(first.replayed()).isGreaterThanOrEqualTo(2);
        awaitCoins(txn.userId(), 10);

        // Replaying again is harmless: progress was committed, and anything re-sent is deduped.
        dlqReplayer.replayAll(Duration.ofMillis(500));
        sendSentinel(txn);
        awaitCoins(txn.userId(), 11);
        assertThat(earnJournals(txn.externalTxnId())).isEqualTo(1);
    }

    @Test
    void coinsCreditedIsPublishedFromTheOutboxToRewardsEventsKeyedByUser() {
        Txn txn = newTxn("AIRLINE", 20_000L);
        send(txn.event(CardTransactionEventTypes.AUTHORIZED));
        send(txn.event(CardTransactionEventTypes.CLEARED));
        awaitCoins(txn.userId(), 10);

        ConsumerRecord<String, String> event = awaitRecord(RewardsEventTypes.TOPIC, 3,
                r -> txn.userId().toString().equals(r.key()) && r.value().contains(RewardsEventTypes.COINS_CREDITED));
        assertThat(tree(event.value()).get("payload").get("coins").asLong()).isEqualTo(10);
        assertThat(RetryHeaders.get(event.headers(), KafkaOutboxSender.EVENT_ID_HEADER))
                .isEqualTo(tree(event.value()).get("event_id").asText());
        await(() -> jdbc.sql("SELECT COUNT(*)::int FROM outbox WHERE aggregate_id = :u AND published_at IS NULL")
                .param("u", txn.userId().toString()).query(Integer.class).single() == 0, () -> "outbox drained");
    }

    // ---------------------------------------------------------------- helpers

    record Txn(String externalTxnId, UUID cardId, UUID userId, String category, long amountPaise) {
        String cardKey() {
            return cardId.toString();
        }

        String event(String type) {
            CardTransactionPayload payload = new CardTransactionPayload(externalTxnId, cardId, userId, "Test Merchant",
                    "3000", category, amountPaise, "INR");
            EventEnvelope<CardTransactionPayload> envelope = new EventEnvelope<>(UUID.randomUUID(), type, 1,
                    Instant.parse("2026-06-15T00:00:00Z"), "card_transaction", cardKey(), null, null, "test", payload);
            try {
                return EventJsonMapper.INSTANCE.writeValueAsString(envelope);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        UUID eventIdOf(String json) {
            return CardTransactionConsumerIntegrationTest.eventIdOf(json);
        }
    }

    Txn newTxn(String category, long amountPaise) {
        Txn txn = new Txn("ext-" + UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), category, amountPaise);
        usersToCheck.add(txn.userId());
        return txn;
    }

    /** A 1-coin GROCERY transaction for the same user and card: same Kafka key, so it is consumed after everything sent before it. */
    void sendSentinel(Txn txn) {
        Txn sentinel = new Txn("sentinel-" + UUID.randomUUID(), txn.cardId(), txn.userId(), "GROCERY", 10_000L);
        send(sentinel.event(CardTransactionEventTypes.AUTHORIZED));
        send(sentinel.event(CardTransactionEventTypes.CLEARED));
    }

    void send(String json) {
        JsonNode node = tree(json);
        send(node.get("aggregate_id").asText(), json);
    }

    void send(String key, String value) {
        try {
            kafkaTemplate.send(CardTransactionTopics.MAIN, key, value).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    void sendToDlq(String key, String value) {
        ProducerRecord<String, String> record = new ProducerRecord<>(CardTransactionTopics.DLQ, key, value);
        record.headers().add(RetryHeaders.ORIGINAL_TOPIC, RetryHeaders.bytes(CardTransactionTopics.MAIN));
        record.headers().add(RetryHeaders.ERROR_REASON, RetryHeaders.bytes("TEST"));
        try {
            kafkaTemplate.send(record).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    void awaitCoins(UUID userId, long expected) {
        await(() -> walletAvailable(userId).orElse(-1L) == expected,
                () -> "wallet of " + userId + " = " + walletAvailable(userId) + ", expected " + expected);
        // Hold still briefly: a double credit landing just after the target would still be caught.
        sleep(300);
        assertThat(walletAvailable(userId)).contains(expected);
    }

    void awaitCount(String outcome, double atLeast) {
        await(() -> metrics.count(outcome) >= atLeast, () -> outcome + " count " + metrics.count(outcome) + " < " + atLeast);
    }

    ConsumerRecord<String, String> awaitDlq(Predicate<ConsumerRecord<String, String>> match) {
        return awaitRecord(CardTransactionTopics.DLQ, 1, match);
    }

    ConsumerRecord<String, String> awaitRecord(String topic, int partitions, Predicate<ConsumerRecord<String, String>> match) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-dlq-reader-" + UUID.randomUUID(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            List<TopicPartition> tps = new ArrayList<>();
            for (int p = 0; p < partitions; p++) {
                tps.add(new TopicPartition(topic, p));
            }
            consumer.assign(tps);
            consumer.seekToBeginning(tps);
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(300))) {
                    if (match.test(record)) {
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("no matching record reached " + topic + " within 30s");
    }

    static void await(BooleanSupplier condition, java.util.function.Supplier<String> describe) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep(100);
        }
        throw new AssertionError("timed out after 30s: " + describe.get());
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    Optional<Long> walletAvailable(UUID userId) {
        return jdbc.sql("SELECT available FROM coin_wallets WHERE user_id = :u").param("u", userId)
                .query(Long.class).optional();
    }

    long availablePlusReserved(UUID userId) {
        return jdbc.sql("SELECT COALESCE(SUM(available + reserved), 0) FROM coin_wallets WHERE user_id = :u")
                .param("u", userId).query(Long.class).single();
    }

    long ledgerBalance(UUID userId) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END), 0)
                FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id
                WHERE a.code = :code
                """).param("code", "USER:" + userId + ":COINS").query(Long.class).single();
    }

    int earnJournals(String externalTxnId) {
        return jdbc.sql("SELECT COUNT(*)::int FROM ledger_journals WHERE source_type = 'EARN' AND source_id = :s")
                .param("s", externalTxnId).query(Integer.class).single();
    }

    int processedRows(UUID eventId) {
        return jdbc.sql("SELECT COUNT(*)::int FROM processed_messages WHERE consumer = :c AND message_id = :m")
                .param("c", CardTransactionEventHandler.CONSUMER).param("m", eventId).query(Integer.class).single();
    }

    static JsonNode tree(String json) {
        try {
            return EventJsonMapper.INSTANCE.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static UUID eventIdOf(String json) {
        try {
            JsonNode id = EventJsonMapper.INSTANCE.readTree(json).get("event_id");
            return id == null ? null : UUID.fromString(id.asText());
        } catch (Exception e) {
            return null; // poison records have no readable id
        }
    }
}
