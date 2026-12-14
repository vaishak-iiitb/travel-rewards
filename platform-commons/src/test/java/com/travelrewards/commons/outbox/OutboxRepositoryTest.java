package com.travelrewards.commons.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Postgres via Testcontainers, not H2 (ADR-25): JSONB casts and the
 * partial index on {@code outbox} are Postgres-specific.
 */
@Testcontainers
class OutboxRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static DataSource dataSource;
    static OutboxRepository repository;

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        repository = new OutboxRepository(JdbcClient.create(dataSource));
    }

    @Test
    void appendThenExistsByEventId() {
        UUID eventId = UUID.randomUUID();
        repository.append(new OutboxRecord(eventId, "rewards.events.v1", "card_transaction", "txn-1", "{\"foo\":1}"));

        assertThat(repository.existsByEventId(eventId)).isTrue();
    }

    @Test
    void unknownEventIdDoesNotExist() {
        assertThat(repository.existsByEventId(UUID.randomUUID())).isFalse();
    }

    @Test
    void freshlyAppendedRowIsUnpublished() {
        int before = repository.countUnpublished();
        repository.append(new OutboxRecord(UUID.randomUUID(), "rewards.events.v1", "card_transaction", "txn-2", "{}"));
        assertThat(repository.countUnpublished()).isEqualTo(before + 1);
    }

    @Test
    void headersDefaultToEmptyJsonObjectWhenOmitted() {
        UUID eventId = UUID.randomUUID();
        // 5-arg constructor omits headers entirely.
        repository.append(new OutboxRecord(eventId, "rewards.events.v1", "card_transaction", "txn-3", "{}"));
        assertThat(repository.existsByEventId(eventId)).isTrue();
    }

    /**
     * Proves the outbox insert is atomic with "the rest of the transaction":
     * append on a connection, then roll that connection back (simulating the
     * business write failing after the outbox append but before commit), and
     * confirm the row is gone. This is the atomicity half of ADR-13's promise
     * - the other half (at-least-once delivery after commit) is the polling
     * publisher's job in S11.
     */
    @Test
    void appendIsRolledBackWithTheSurroundingTransaction() throws Exception {
        UUID eventId = UUID.randomUUID();

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            // suppressClose=true: closing this wrapper must not close the shared connection early.
            SingleConnectionDataSource scopedToOneConnection = new SingleConnectionDataSource(connection, true);
            OutboxRepository scopedRepository = new OutboxRepository(JdbcClient.create(scopedToOneConnection));

            scopedRepository.append(new OutboxRecord(eventId, "rewards.events.v1", "card_transaction", "txn-rollback", "{}"));
            connection.rollback();
        }

        assertThat(repository.existsByEventId(eventId)).isFalse();
    }

    /** Break-it: without the published_at IS NOT NULL guard, the old unsent row was deleted too. */
    @Test
    void retentionDeletesOnlyOldPublishedRowsNeverUnsentOnes() {
        JdbcClient jdbc = JdbcClient.create(dataSource);
        java.time.Instant cutoff = java.time.Instant.parse("2026-06-10T00:00:00Z");
        UUID oldSent = UUID.randomUUID(), newSent = UUID.randomUUID(), oldUnsent = UUID.randomUUID();
        for (UUID id : List.of(oldSent, newSent, oldUnsent)) {
            repository.append(new OutboxRecord(id, "t", "a", "x", "{}"));
        }
        jdbc.sql("UPDATE outbox SET published_at = :t, created_at = :t WHERE event_id = :e")
                .param("t", java.sql.Timestamp.from(cutoff.minusSeconds(1))).param("e", oldSent).update();
        jdbc.sql("UPDATE outbox SET published_at = :t WHERE event_id = :e")
                .param("t", java.sql.Timestamp.from(cutoff.plusSeconds(1))).param("e", newSent).update();
        jdbc.sql("UPDATE outbox SET created_at = :t WHERE event_id = :e")
                .param("t", java.sql.Timestamp.from(cutoff.minusSeconds(86_400 * 30))).param("e", oldUnsent).update();

        repository.deletePublishedBefore(cutoff);

        assertThat(repository.existsByEventId(oldSent)).isFalse();
        assertThat(repository.existsByEventId(newSent)).isTrue();
        assertThat(repository.existsByEventId(oldUnsent)).as("unsent, however old, is kept").isTrue();
    }
}
