package com.travelrewards.spend;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.events.validation.EventSchemaValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.events.EventJsonMapper;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Real Kafka via Testcontainers (ADR-25's Testcontainers-first stance,
 * applied to Kafka the same way the rest of this project applies it to
 * Postgres): proves the simulator actually creates the right topics with
 * the right partition counts, and that every message it publishes is both
 * schema-valid and lands on the partition its card_id key maps to.
 *
 * <p>Test broker image note: {@code docker-compose.yml}'s dev stack runs the
 * official {@code apache/kafka} KRaft image directly. This test instead uses
 * {@code confluentinc/cp-kafka} via the older, far more battle-tested
 * {@code org.testcontainers.containers.KafkaContainer} - a deliberate,
 * pragmatic choice: two consecutive attempts at the newer
 * {@code org.testcontainers.kafka.KafkaContainer} (purpose-built for the
 * apache/kafka image) hit real version-specific incompatibilities - first
 * an {@code asCompatibleSubstituteFor} misconfiguration running the wrong
 * vendor's startup script entirely, then a genuine bug where that image's
 * own Docker entrypoint script computes {@code advertised.listeners} as the
 * non-routable {@code 0.0.0.0} under Testcontainers' default setup. Neither
 * is fixable with confidence without a live loop to verify against. This
 * test only needs standard Kafka protocol behavior - topics, a real
 * producer, a real consumer - not a specific vendor's packaging, so trading
 * "exactly matches the dev-stack image" for "uses the combination
 * Testcontainers' own documentation has relied on for years" is the right
 * call here.
 */
@Testcontainers
class KafkaPublishingIntegrationTest {

    @Container
    static KafkaContainer kafka = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    private KafkaConsumer<String, String> consumer;

    @BeforeEach
    void setUpConsumer() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "test-consumer-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        consumer = new KafkaConsumer<>(props);
    }

    @AfterEach
    void closeConsumer() {
        consumer.close();
    }

    @Test
    void ensureExistCreatesAllFourTopicsWithCorrectPartitionCounts() throws Exception {
        KafkaTopics.ensureExist(kafka.getBootstrapServers());

        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        try (Admin admin = Admin.create(props)) {
            var descriptions = admin.describeTopics(List.of(
                    KafkaTopics.CARD_TRANSACTIONS,
                    KafkaTopics.CARD_TRANSACTIONS_RETRY_5S,
                    KafkaTopics.CARD_TRANSACTIONS_RETRY_1M,
                    KafkaTopics.CARD_TRANSACTIONS_DLQ)).allTopicNames().get();

            assertThat(descriptions.get(KafkaTopics.CARD_TRANSACTIONS).partitions()).hasSize(6);
            assertThat(descriptions.get(KafkaTopics.CARD_TRANSACTIONS_RETRY_5S).partitions()).hasSize(6);
            assertThat(descriptions.get(KafkaTopics.CARD_TRANSACTIONS_RETRY_1M).partitions()).hasSize(6);
            assertThat(descriptions.get(KafkaTopics.CARD_TRANSACTIONS_DLQ).partitions()).hasSize(1);
        }
    }

    @Test
    void ensureExistIsIdempotentWhenTopicsAlreadyExist() {
        KafkaTopics.ensureExist(kafka.getBootstrapServers());
        KafkaTopics.ensureExist(kafka.getBootstrapServers()); // must not throw on the second call
    }

    @Test
    void publishedEventsAreValidAgainstBothSchemasAndReadableFromTheRealTopic() throws Exception {
        KafkaTopics.ensureExist(kafka.getBootstrapServers());
        SimulatorConfig config = new SimulatorConfig(kafka.getBootstrapServers(), 5, 20, 0.1, 0.1, 0.1, 123L);
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        try (KafkaEventPublisher publisher = new KafkaEventPublisher(kafka.getBootstrapServers())) {
            events.forEach(publisher::publish);
            publisher.flush();
        }

        // The @Container is static (shared across every test in this class, for
        // speed - restarting a broker per test is unnecessarily slow), so this
        // consumer's auto.offset.reset=earliest will also read whatever other
        // test methods already published to this same long-lived topic. Asserting
        // an exact message count would therefore depend on test execution order -
        // not a property of the thing actually being tested. The correct
        // assertion is a superset check: every event THIS test published must be
        // present, readable, and schema-valid, regardless of what else is on the
        // topic - the same assumption a real consumer has to make, since nothing
        // guarantees a topic starts empty in production either.
        Set<String> expectedEventIds = events.stream().map(e -> e.eventId().toString()).collect(Collectors.toSet());

        consumer.subscribe(List.of(KafkaTopics.CARD_TRANSACTIONS));
        List<String> consumedValues = new java.util.ArrayList<>();
        Set<String> consumedEventIds = new java.util.HashSet<>();
        long deadline = System.currentTimeMillis() + 20_000;
        while (!consumedEventIds.containsAll(expectedEventIds) && System.currentTimeMillis() < deadline) {
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
            for (var r : records) {
                consumedValues.add(r.value());
                consumedEventIds.add(EventJsonMapper.INSTANCE.readTree(r.value()).get("event_id").asText());
            }
        }

        assertThat(consumedEventIds).containsAll(expectedEventIds);
        for (String json : consumedValues) {
            EventSchemaValidator.validateEnvelope(json);
            JsonNode envelope = EventJsonMapper.INSTANCE.readTree(json);
            EventSchemaValidator.validateCardTransactionPayload(EventJsonMapper.INSTANCE.writeValueAsString(envelope.get("payload")));
        }
    }

    @Test
    void eventsForTheSameCardAlwaysLandOnTheSamePartition() throws Exception {
        KafkaTopics.ensureExist(kafka.getBootstrapServers());
        // 1 user -> 1 card -> every event in this run shares one partition key.
        SimulatorConfig config = new SimulatorConfig(kafka.getBootstrapServers(), 1, 10, 0.2, 0, 0, 55L);
        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        try (KafkaEventPublisher publisher = new KafkaEventPublisher(kafka.getBootstrapServers())) {
            events.forEach(publisher::publish);
            publisher.flush();
        }

        consumer.assign(consumer.partitionsFor(KafkaTopics.CARD_TRANSACTIONS).stream()
                .map(p -> new org.apache.kafka.common.TopicPartition(p.topic(), p.partition()))
                .toList());
        consumer.seekToBeginning(consumer.assignment());

        Map<Integer, Integer> countsByPartition = new java.util.HashMap<>();
        long deadline = System.currentTimeMillis() + 15_000;
        int total = 0;
        while (total < events.size() && System.currentTimeMillis() < deadline) {
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
            for (var r : records) {
                countsByPartition.merge(r.partition(), 1, Integer::sum);
                total++;
            }
        }

        assertThat(countsByPartition).hasSize(1); // every event for this one card landed on exactly one partition
        assertThat(countsByPartition.values().iterator().next()).isEqualTo(events.size());
    }
}
