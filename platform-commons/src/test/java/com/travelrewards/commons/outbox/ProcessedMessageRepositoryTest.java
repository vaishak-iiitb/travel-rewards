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
}
