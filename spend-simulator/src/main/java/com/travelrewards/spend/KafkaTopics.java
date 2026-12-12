package com.travelrewards.spend;

import com.travelrewards.events.cardtxn.CardTransactionTopics;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.errors.TopicExistsException;

/**
 * Topic names and partition counts from ADR-12's table, plus idempotent
 * creation (a Java {@link Admin} client, not a shell script - keeps setup
 * portable and testable against Testcontainers Kafka the same way the rest
 * of this project tests against Testcontainers Postgres).
 */
public final class KafkaTopics {

    public static final String CARD_TRANSACTIONS = CardTransactionTopics.MAIN;
    public static final String CARD_TRANSACTIONS_RETRY_5S = CardTransactionTopics.RETRY_5S;
    public static final String CARD_TRANSACTIONS_RETRY_1M = CardTransactionTopics.RETRY_1M;
    public static final String CARD_TRANSACTIONS_DLQ = CardTransactionTopics.DLQ;

    private static final int MAIN_PARTITIONS = CardTransactionTopics.MAIN_PARTITIONS;
    private static final int DLQ_PARTITIONS = CardTransactionTopics.DLQ_PARTITIONS;

    private KafkaTopics() {}

    /** Idempotent: a topic that already exists (TopicExistsException) is treated as success, not an error. */
    public static void ensureExist(String bootstrapServers) {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);

        try (Admin admin = Admin.create(props)) {
            List<NewTopic> topics = List.of(
                    new NewTopic(CARD_TRANSACTIONS, MAIN_PARTITIONS, (short) 1),
                    new NewTopic(CARD_TRANSACTIONS_RETRY_5S, MAIN_PARTITIONS, (short) 1),
                    new NewTopic(CARD_TRANSACTIONS_RETRY_1M, MAIN_PARTITIONS, (short) 1),
                    new NewTopic(CARD_TRANSACTIONS_DLQ, DLQ_PARTITIONS, (short) 1));

            var result = admin.createTopics(topics);
            for (var entry : result.values().entrySet()) {
                try {
                    entry.getValue().get();
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw new IllegalStateException("Failed to create topic " + entry.getKey(), e.getCause());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating topics", e);
        }
    }
}
