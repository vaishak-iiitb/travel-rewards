package com.travelrewards.rewards.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Real Postgres via Testcontainers (ADR-25): the append-only trigger and JSONB/UUID handling are Postgres-specific. */
@Testcontainers
class LedgerServiceTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static JdbcClient jdbcClient;
    static LedgerService ledgerService;
    static LedgerAccountRepository accountRepository;

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        DataSource dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbcClient = JdbcClient.create(dataSource);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        ledgerService = new LedgerService(jdbcClient, fixedClock);
        accountRepository = new LedgerAccountRepository(jdbcClient, fixedClock);
    }

    private LedgerAccount expenseAccount;
    private LedgerAccount userAccount;

    @BeforeEach
    void freshAccountsPerTest() {
        // Unique code per test run avoids cross-test interference on the shared container.
        expenseAccount = accountRepository.systemAccount("SYS:REWARDS_EXPENSE:" + UUID.randomUUID(), AccountType.EXPENSE);
        userAccount = accountRepository.userCoinsAccount(UUID.randomUUID());
    }

    @Test
    void postingAnEarnJournalCreditsTheUserAccount() {
        String sourceId = "txn-" + UUID.randomUUID();
        Journal journal = new Journal("EARN", sourceId, List.of(
                Entry.debit(expenseAccount.id(), 500),
                Entry.credit(userAccount.id(), 500)));

        ledgerService.post(journal);

        assertThat(ledgerService.balanceOf(userAccount.id())).isEqualTo(500);
        assertThat(ledgerService.balanceOf(expenseAccount.id())).isEqualTo(-500);
    }

    @Test
    void postingTheSameSourceTwiceIsIdempotentAndDoesNotDoublePost() {
        String sourceId = "txn-" + UUID.randomUUID();
        Journal journal = new Journal("EARN", sourceId, List.of(
                Entry.debit(expenseAccount.id(), 300),
                Entry.credit(userAccount.id(), 300)));

        UUID firstId = ledgerService.post(journal);
        UUID secondId = ledgerService.post(journal); // simulates a redelivered Kafka message / retried saga step

        assertThat(secondId).isEqualTo(firstId);
        assertThat(ledgerService.balanceOf(userAccount.id())).isEqualTo(300); // not 600
        assertThat(ledgerService.entryCountForJournal(firstId)).isEqualTo(2); // not 4
    }

    @Test
    void postingWithAnUnbalancedJournalNeverReachesTheDatabase() {
        Journal broken = new Journal("EARN", "txn-broken-" + UUID.randomUUID(), List.of(
                Entry.debit(expenseAccount.id(), 100),
                Entry.credit(userAccount.id(), 99)));

        assertThatThrownBy(() -> ledgerService.post(broken)).isInstanceOf(UnbalancedJournalException.class);

        // No partial journal row should have been written.
        Integer journalCount = jdbcClient.sql("SELECT COUNT(*)::int FROM ledger_journals WHERE source_type = 'EARN' AND source_id = :id")
                .param("id", broken.sourceId())
                .query(Integer.class)
                .single();
        assertThat(journalCount).isZero();
    }

    @Test
    void updatingALedgerEntryIsRejectedByTheAppendOnlyTrigger() {
        Journal journal = new Journal("EARN", "txn-immutable-" + UUID.randomUUID(), List.of(
                Entry.debit(expenseAccount.id(), 100),
                Entry.credit(userAccount.id(), 100)));
        ledgerService.post(journal);

        assertThatThrownBy(() -> jdbcClient.sql("UPDATE ledger_entries SET amount = 999 WHERE account_id = :id")
                .param("id", userAccount.id())
                .update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void deletingALedgerJournalIsRejectedByTheAppendOnlyTrigger() {
        String sourceId = "txn-nodelete-" + UUID.randomUUID();
        Journal journal = new Journal("EARN", sourceId, List.of(
                Entry.debit(expenseAccount.id(), 50),
                Entry.credit(userAccount.id(), 50)));
        ledgerService.post(journal);

        assertThatThrownBy(() -> jdbcClient.sql("DELETE FROM ledger_journals WHERE source_type = 'EARN' AND source_id = :id")
                .param("id", sourceId)
                .update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }

    @Test
    void redeemJournalDebitsTheUserAccountAndCreditsTheRedeemedContraAccount() {
        LedgerAccount redeemed = accountRepository.systemAccount("SYS:REDEEMED:" + UUID.randomUUID(), AccountType.CONTRA);
        // seed the user with an earn first
        ledgerService.post(new Journal("EARN", "seed-" + UUID.randomUUID(), List.of(
                Entry.debit(expenseAccount.id(), 1000),
                Entry.credit(userAccount.id(), 1000))));

        ledgerService.post(new Journal("REDEEM", "booking-" + UUID.randomUUID(), List.of(
                Entry.debit(userAccount.id(), 400),
                Entry.credit(redeemed.id(), 400))));

        assertThat(ledgerService.balanceOf(userAccount.id())).isEqualTo(600); // 1000 earned - 400 redeemed
    }

    /**
     * Randomized-operations property test (ADR-25 mentions jqwik as optional;
     * this is the same idea using a seeded java.util.Random instead of
     * pulling in a new dependency for one test). Posts many random 2-entry
     * journals across a pool of accounts and asserts the *global* ledger
     * invariant - sum(all debits) = sum(all credits) across the entire table,
     * not just within one journal - still holds after all of them.
     */
    @Test
    void globalLedgerStaysBalancedAcrossManyRandomJournals() {
        Random random = new Random(42); // fixed seed: deterministic, reproducible failures
        List<LedgerAccount> pool = List.of(
                accountRepository.systemAccount("SYS:POOL_A:" + UUID.randomUUID(), AccountType.EXPENSE),
                accountRepository.userCoinsAccount(UUID.randomUUID()),
                accountRepository.userCoinsAccount(UUID.randomUUID()),
                accountRepository.userCoinsAccount(UUID.randomUUID()));

        String batchId = UUID.randomUUID().toString();
        for (int i = 0; i < 200; i++) {
            LedgerAccount from = pool.get(random.nextInt(pool.size()));
            LedgerAccount to = pool.get(random.nextInt(pool.size()));
            if (from.id().equals(to.id())) {
                continue; // skip self-transfers, not a meaningful posting
            }
            long amount = 1 + random.nextInt(1000);
            ledgerService.post(new Journal("EARN", batchId + "-" + i, List.of(
                    Entry.debit(from.id(), amount),
                    Entry.credit(to.id(), amount))));
        }

        Long totalDebit = jdbcClient.sql("SELECT COALESCE(SUM(amount),0) FROM ledger_entries WHERE direction = 'DEBIT'")
                .query(Long.class).single();
        Long totalCredit = jdbcClient.sql("SELECT COALESCE(SUM(amount),0) FROM ledger_entries WHERE direction = 'CREDIT'")
                .query(Long.class).single();

        assertThat(totalDebit).isEqualTo(totalCredit);
    }
}
