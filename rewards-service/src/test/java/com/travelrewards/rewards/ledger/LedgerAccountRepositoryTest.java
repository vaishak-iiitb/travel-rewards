package com.travelrewards.rewards.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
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
class LedgerAccountRepositoryTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static LedgerAccountRepository repository;

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        DataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        repository = new LedgerAccountRepository(JdbcClient.create(dataSource), Clock.systemUTC());
    }

    @Test
    void createsANewSystemAccountOnFirstUse() {
        LedgerAccount account = repository.systemAccount("SYS:REWARDS_EXPENSE", AccountType.EXPENSE);

        assertThat(account.code()).isEqualTo("SYS:REWARDS_EXPENSE");
        assertThat(account.type()).isEqualTo(AccountType.EXPENSE);
        assertThat(account.userId()).isNull();
    }

    @Test
    void secondCallWithSameCodeReturnsTheSameAccountNotANewOne() {
        LedgerAccount first = repository.systemAccount("SYS:REDEEMED", AccountType.CONTRA);
        LedgerAccount second = repository.systemAccount("SYS:REDEEMED", AccountType.CONTRA);

        assertThat(second.id()).isEqualTo(first.id());
    }

    @Test
    void userCoinsAccountUsesTheConventionalCodeAndCarriesTheUserId() {
        UUID userId = UUID.randomUUID();
        LedgerAccount account = repository.userCoinsAccount(userId);

        assertThat(account.code()).isEqualTo("USER:" + userId + ":COINS");
        assertThat(account.type()).isEqualTo(AccountType.LIABILITY);
        assertThat(account.userId()).isEqualTo(userId);
    }

    @Test
    void differentUsersGetDifferentAccountsEvenThoughTypeMatches() {
        LedgerAccount a = repository.userCoinsAccount(UUID.randomUUID());
        LedgerAccount b = repository.userCoinsAccount(UUID.randomUUID());

        assertThat(a.id()).isNotEqualTo(b.id());
        assertThat(a.code()).isNotEqualTo(b.code());
    }
}
