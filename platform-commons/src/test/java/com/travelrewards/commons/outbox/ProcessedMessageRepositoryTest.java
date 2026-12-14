package com.travelrewards.commons.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class ProcessedMessageRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static ProcessedMessageRepository repository;

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        DataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        repository = new ProcessedMessageRepository(JdbcClient.create(dataSource));
    }

    @Test
    void firstInsertForAMessageSucceeds() {
        assertThat(repository.tryInsert("rewards-consumer", UUID.randomUUID())).isTrue();
    }

    @Test
    void duplicateMessageIdForSameConsumerIsRejected() {
        UUID messageId = UUID.randomUUID();
        assertThat(repository.tryInsert("rewards-consumer", messageId)).isTrue();
        assertThat(repository.tryInsert("rewards-consumer", messageId)).isFalse();
        assertThat(repository.tryInsert("rewards-consumer", messageId)).isFalse(); // redelivery a 3rd time - still false
    }

    @Test
    void sameMessageIdForDifferentConsumersIsIndependent() {
        UUID messageId = UUID.randomUUID();
        assertThat(repository.tryInsert("consumer-a", messageId)).isTrue();
        assertThat(repository.tryInsert("consumer-b", messageId)).isTrue();
        // and each is still deduped against itself
        assertThat(repository.tryInsert("consumer-a", messageId)).isFalse();
    }

    /** Break-it: with the cutoff filter removed, the recent row was deleted too. */
    @Test
    void retentionDeletesOnlyRowsOlderThanTheCutoff() {
        JdbcClient jdbc = JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        String consumer = "retention-" + UUID.randomUUID();
        UUID old = UUID.randomUUID(), recent = UUID.randomUUID();
        repository.tryInsert(consumer, old);
        repository.tryInsert(consumer, recent);
        java.time.Instant cutoff = java.time.Instant.parse("2026-06-10T00:00:00Z");
        jdbc.sql("UPDATE processed_messages SET processed_at = :t WHERE message_id = :m")
                .param("t", java.sql.Timestamp.from(cutoff.minusSeconds(1))).param("m", old).update();
        jdbc.sql("UPDATE processed_messages SET processed_at = :t WHERE message_id = :m")
                .param("t", java.sql.Timestamp.from(cutoff.plusSeconds(1))).param("m", recent).update();

        repository.deleteProcessedBefore(cutoff);

        assertThat(repository.tryInsert(consumer, old)).as("purged: seen as new").isTrue();
        assertThat(repository.tryInsert(consumer, recent)).as("kept: still a duplicate").isFalse();
    }
}
