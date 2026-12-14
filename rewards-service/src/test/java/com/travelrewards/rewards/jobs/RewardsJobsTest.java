package com.travelrewards.rewards.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.outbox.OutboxPublisher;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.events.rewards.RewardsEventTypes;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.testsupport.MutableClock;
import com.travelrewards.rewards.testsupport.TestUsers;
import com.travelrewards.rewards.wallet.CoinLotAllocationRepository;
import com.travelrewards.rewards.wallet.CoinLotRepository;
import com.travelrewards.rewards.wallet.CoinReservation;
import com.travelrewards.rewards.wallet.CoinReservationRepository;
import com.travelrewards.rewards.wallet.ReservationService;
import com.travelrewards.rewards.wallet.ReservationStatus;
import com.travelrewards.rewards.wallet.Wallet;
import com.travelrewards.rewards.wallet.WalletRepository;
import com.travelrewards.rewards.wallet.WalletService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * S11 jobs against real Postgres with a movable clock. After every test,
 * reconciliation must be clean for every user the test touched (invariants 2 and 3).
 */
@Testcontainers
class RewardsJobsTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    static final MutableClock CLOCK = new MutableClock(START);

    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static WalletService wallets;
    static ReservationService reservations;
    static CoinExpiryService expiry;
    static ReservationSweeper sweeper;
    static ReconciliationService reconciliation;
    static RewardsJobs jobs;
    static SimpleMeterRegistry registry;

    final List<UUID> touched = new ArrayList<>();

    @BeforeAll
    static void wire() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(20);
        dataSource = new HikariDataSource(config);
        jdbc = JdbcClient.create(dataSource);

        WalletRepository walletRepository = new WalletRepository(jdbc);
        CoinLotRepository lots = new CoinLotRepository(jdbc);
        LedgerAccountRepository accounts = new LedgerAccountRepository(jdbc, CLOCK);
        LedgerService ledger = new LedgerService(jdbc, CLOCK);
        wallets = new WalletService(walletRepository, lots, ledger, accounts, CLOCK, dataSource);
        reservations = new ReservationService(walletRepository, lots, new CoinReservationRepository(jdbc),
                new CoinLotAllocationRepository(jdbc), ledger, accounts, CLOCK, dataSource);
        expiry = new CoinExpiryService(jdbc, walletRepository, ledger, accounts, new OutboxRepository(jdbc), CLOCK, dataSource);
        sweeper = new ReservationSweeper(jdbc, reservations, CLOCK);
        reconciliation = new ReconciliationService(jdbc, CLOCK);
        registry = new SimpleMeterRegistry();
        jobs = new RewardsJobs(new OutboxPublisher(jdbc, dataSource, row -> { }, CLOCK, 100),
                expiry, sweeper, reconciliation, registry);
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @BeforeEach
    void resetClock() {
        CLOCK.set(START);
    }

    @AfterEach
    void reconciliationIsCleanForEveryUserTouched() {
        ReconciliationService.Report report = reconciliation.run();
        assertThat(report.ledgerMismatches()).doesNotContainAnyElementsOf(touched);
        assertThat(report.lotMismatches()).doesNotContainAnyElementsOf(touched);
        assertThat(report.reservationMismatches()).doesNotContainAnyElementsOf(touched);
        assertThat(report.unbalancedJournals()).isZero();
    }

    // ------------------------------------------------------------- expiry

    @Test
    void expiryRemovesOnlyDueCoinsPostsAnExpireJournalAndAnOutboxEvent() {
        UUID user = user();
        wallets.credit(user, 100, START.plus(Duration.ofDays(10)), "EARN", "e-" + UUID.randomUUID());
        wallets.credit(user, 50, START.plus(Duration.ofDays(400)), "EARN", "e-" + UUID.randomUUID());

        CLOCK.advance(Duration.ofDays(9));
        assertThat(expireAll()).isZero(); // nothing due yet

        CLOCK.advance(Duration.ofDays(2));
        assertThat(expireAll()).isEqualTo(100);

        assertThat(wallet(user).available()).isEqualTo(50);
        assertThat(ledgerBalance(user)).isEqualTo(50);
        assertThat(count("SELECT COUNT(*)::int FROM ledger_journals j JOIN ledger_entries e ON e.journal_id = j.id "
                + "JOIN ledger_accounts a ON a.id = e.account_id WHERE j.source_type = 'EXPIRE' AND a.code = :p",
                "USER:" + user + ":COINS")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*)::int FROM outbox WHERE aggregate_id = :p AND payload->>'event_type' = '"
                + RewardsEventTypes.COINS_EXPIRED + "'", user.toString())).isEqualTo(1);

        assertThat(expireAll()).as("re-running finds nothing").isZero();
    }

    @Test
    void reservedCoinsAreNotExpiredAndAReleaseAfterExpiryIsExpiredOnTheNextRun() {
        UUID user = user();
        wallets.credit(user, 100, START.plus(Duration.ofDays(10)), "EARN", "e-" + UUID.randomUUID());
        CoinReservation r = reservations.reserve(user, 60, "bk-" + UUID.randomUUID(), START.plus(Duration.ofDays(30)));

        CLOCK.advance(Duration.ofDays(11));
        assertThat(expireAll()).as("only the 40 unreserved coins").isEqualTo(40);
        assertThat(wallet(user).available()).isZero();
        assertThat(wallet(user).reserved()).isEqualTo(60);

        reservations.release(r.id()); // the 60 go back into the (now expired) lot
        assertThat(wallet(user).available()).isEqualTo(60);
        assertThat(expireAll()).isEqualTo(60);
        assertThat(wallet(user).available()).isZero();
        assertThat(ledgerBalance(user)).isZero();
    }

    @Test
    void concurrentExpiryRunsExpireEachCoinExactlyOnce() throws Exception {
        List<UUID> users = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            UUID u = user();
            users.add(u);
            wallets.credit(u, 10, START.plus(Duration.ofDays(1)), "EARN", "e-" + UUID.randomUUID());
        }
        CLOCK.advance(Duration.ofDays(2));

        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<Long>> results = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            results.add(pool.submit(() -> {
                barrier.await();
                return expireAll();
            }));
        }
        long total = 0;
        for (Future<Long> f : results) {
            total += f.get();
        }
        pool.shutdown();

        assertThat(total).isEqualTo(200);
        for (UUID u : users) {
            assertThat(wallet(u).available()).isZero();
            assertThat(ledgerBalance(u)).isZero();
        }
    }

    // ------------------------------------------------------------- sweeper

    @Test
    void sweeperExpiresOverdueReservationsAndRestoresTheCoins() {
        UUID user = user();
        wallets.credit(user, 100, START.plus(Duration.ofDays(365)), "EARN", "e-" + UUID.randomUUID());
        CoinReservation overdue = reservations.reserve(user, 30, "bk-" + UUID.randomUUID(), START.plus(Duration.ofMinutes(15)));
        CoinReservation fresh = reservations.reserve(user, 20, "bk-" + UUID.randomUUID(), START.plus(Duration.ofHours(2)));

        CLOCK.advance(Duration.ofMinutes(16));
        assertThat(sweepAll()).isGreaterThanOrEqualTo(1);

        assertThat(reservations.find(overdue.id()).status()).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(reservations.find(fresh.id()).status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(wallet(user).available()).isEqualTo(80);
        assertThat(wallet(user).reserved()).isEqualTo(20);
        assertThat(sweepAll()).isZero();
    }

    @Test
    void sweeperRacingTheSagaCommitAlwaysEndsInExactlyOneOutcome() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int committed = 0;
        int expired = 0;
        try {
            for (int i = 0; i < 50; i++) {
                CLOCK.set(START);
                UUID user = user();
                wallets.credit(user, 10, START.plus(Duration.ofDays(365)), "EARN", "e-" + UUID.randomUUID());
                CoinReservation r = reservations.reserve(user, 10, "bk-" + UUID.randomUUID(), START.plus(Duration.ofMinutes(15)));
                // Just before the TTL: commit is still allowed (past it, commit is refused outright),
                // so this really races a legal commit against expire().
                CLOCK.advance(Duration.ofMinutes(14));

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> commit = pool.submit(() -> {
                    barrier.await();
                    try {
                        reservations.commit(r.id());
                    } catch (ConflictException lostToTheSweeper) {
                        // expected when the sweeper won
                    }
                    return null;
                });
                Future<?> sweep = pool.submit(() -> {
                    barrier.await();
                    return reservations.expire(r.id());
                });
                commit.get();
                sweep.get();

                ReservationStatus status = reservations.find(r.id()).status();
                assertThat(status).isIn(ReservationStatus.COMMITTED, ReservationStatus.EXPIRED);
                if (status == ReservationStatus.COMMITTED) {
                    committed++;
                    assertThat(wallet(user).available()).isZero();
                } else {
                    expired++;
                    assertThat(wallet(user).available()).isEqualTo(10);
                }
                assertThat(wallet(user).reserved()).isZero();
                assertThat(ledgerBalance(user)).isEqualTo(wallet(user).available());
            }
        } finally {
            pool.shutdown();
        }
        assertThat(committed + expired).isEqualTo(50);
    }

    // ------------------------------------------------------------- reconciliation

    @Test
    void reconciliationDetectsADeliberatelyCorruptedWalletAndRaisesTheGauge() {
        UUID user = user();
        wallets.credit(user, 100, START.plus(Duration.ofDays(365)), "EARN", "e-" + UUID.randomUUID());
        assertThat(jobs.runReconciliation().ledgerMismatches()).doesNotContain(user);

        jdbc.sql("UPDATE coin_wallets SET available = available + 5 WHERE user_id = :u").param("u", user).update();
        try {
            ReconciliationService.Report report = jobs.runReconciliation();
            assertThat(report.ledgerMismatches()).contains(user);
            assertThat(report.lotMismatches()).contains(user);
            assertThat(report.mismatches()).isGreaterThanOrEqualTo(2);
            assertThat(registry.get("rewards.reconciliation.mismatches").gauge().value()).isGreaterThanOrEqualTo(2);
        } finally {
            jdbc.sql("UPDATE coin_wallets SET available = available - 5 WHERE user_id = :u").param("u", user).update();
        }
        assertThat(jobs.runReconciliation().ledgerMismatches()).doesNotContain(user);
    }

    @Test
    void reconciliationDetectsReservedDrift() {
        UUID user = user();
        wallets.credit(user, 100, START.plus(Duration.ofDays(365)), "EARN", "e-" + UUID.randomUUID());
        reservations.reserve(user, 10, "bk-" + UUID.randomUUID(), START.plus(Duration.ofDays(1)));
        jdbc.sql("UPDATE coin_wallets SET reserved = reserved + 1 WHERE user_id = :u").param("u", user).update();
        try {
            assertThat(reconciliation.run().reservationMismatches()).contains(user);
        } finally {
            jdbc.sql("UPDATE coin_wallets SET reserved = reserved - 1 WHERE user_id = :u").param("u", user).update();
        }
    }

    @Test
    void reconciliationReportsExpiredButUnsweptCoinsWithoutCallingThemAMismatch() {
        UUID user = user();
        wallets.credit(user, 7, START.plus(Duration.ofDays(1)), "EARN", "e-" + UUID.randomUUID());
        CLOCK.advance(Duration.ofDays(2));
        ReconciliationService.Report report = reconciliation.run();
        assertThat(report.expiredUnswept()).isGreaterThanOrEqualTo(7);
        assertThat(report.lotMismatches()).doesNotContain(user);
        expireAll();
    }

    // ------------------------------------------------------------- helpers

    UUID user() {
        UUID u = TestUsers.insert(jdbc);
        touched.add(u);
        return u;
    }

    static long expireAll() {
        long coins = 0;
        CoinExpiryService.Result r;
        do {
            r = expiry.expireDue(7);
            coins += r.coins();
        } while (r.users() > 0);
        return coins;
    }

    static int sweepAll() {
        int total = 0;
        int n;
        do {
            n = sweeper.sweep(10);
            total += n;
        } while (n > 0);
        return total;
    }

    static Wallet wallet(UUID user) {
        return wallets.walletOf(user);
    }

    static long ledgerBalance(UUID user) {
        return jdbc.sql("""
                SELECT COALESCE(SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END), 0)
                FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id WHERE a.code = :c
                """).param("c", "USER:" + user + ":COINS").query(Long.class).single();
    }

    static int count(String sql, Object param) {
        return jdbc.sql(sql).param("p", param).query(Integer.class).single();
    }
}
