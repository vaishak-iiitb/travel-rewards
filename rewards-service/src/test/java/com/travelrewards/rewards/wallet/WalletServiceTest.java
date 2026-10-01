package com.travelrewards.rewards.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.testsupport.TestUsers;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
class WalletServiceTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static DataSource dataSource;
    static JdbcClient jdbcClient;
    static WalletService walletService;
    static WalletRepository walletRepository;
    static CoinLotRepository coinLotRepository;
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbcClient = JdbcClient.create(dataSource);
        walletRepository = new WalletRepository(jdbcClient);
        coinLotRepository = new CoinLotRepository(jdbcClient);
        LedgerAccountRepository ledgerAccountRepository = new LedgerAccountRepository(jdbcClient, CLOCK);
        LedgerService ledgerService = new LedgerService(jdbcClient, CLOCK);
        walletService = new WalletService(walletRepository, coinLotRepository, ledgerService, ledgerAccountRepository, CLOCK, dataSource);
    }

    @Test
    void creditingCreatesALotWithTheGivenExpiryAndIncreasesAvailable() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant expiry = CLOCK.instant().plus(365, ChronoUnit.DAYS);

        walletService.credit(userId, 500, expiry, "EARN", "txn-" + UUID.randomUUID());

        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(500);
        assertThat(coinLotRepository.countForUser(userId)).isEqualTo(1);

        List<CoinLot> lots = coinLotRepository.expiringSoon(userId, expiry.plusSeconds(1));
        assertThat(lots).hasSize(1);
        assertThat(lots.get(0).remaining()).isEqualTo(500);
        assertThat(lots.get(0).expiresAt()).isEqualTo(expiry);
        assertThat(lots.get(0).earnedAt()).isEqualTo(CLOCK.instant());
    }

    @Test
    void walletAvailableEqualsSumOfLotsAfterSeveralCredits() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant expiry = CLOCK.instant().plus(365, ChronoUnit.DAYS);

        walletService.credit(userId, 100, expiry, "EARN", "txn-a-" + UUID.randomUUID());
        walletService.credit(userId, 250, expiry, "EARN", "txn-b-" + UUID.randomUUID());
        walletService.credit(userId, 75, expiry, "EARN", "txn-c-" + UUID.randomUUID());

        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(425);
        assertThat(coinLotRepository.sumRemaining(userId)).isEqualTo(425);
        assertThat(coinLotRepository.countForUser(userId)).isEqualTo(3);
    }

    @Test
    void creditingTwiceWithTheSameSourceIsIdempotentAndDoesNotDoubleCredit() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant expiry = CLOCK.instant().plus(365, ChronoUnit.DAYS);
        String sourceId = "txn-dup-" + UUID.randomUUID();

        walletService.credit(userId, 200, expiry, "EARN", sourceId);
        walletService.credit(userId, 200, expiry, "EARN", sourceId); // redelivered message / retried call

        assertThat(walletService.walletOf(userId).available()).isEqualTo(200); // not 400
        assertThat(coinLotRepository.countForUser(userId)).isEqualTo(1); // not 2
    }

    @Test
    void creditRejectsZeroOrNegativeCoins() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant expiry = CLOCK.instant().plus(365, ChronoUnit.DAYS);

        assertThatThrownBy(() -> walletService.credit(userId, 0, expiry, "EARN", "txn-zero"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> walletService.credit(userId, -10, expiry, "EARN", "txn-neg"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void differentUsersWalletsAreIndependent() {
        UUID userA = TestUsers.insert(jdbcClient);
        UUID userB = TestUsers.insert(jdbcClient);
        Instant expiry = CLOCK.instant().plus(365, ChronoUnit.DAYS);

        walletService.credit(userA, 1000, expiry, "EARN", "txn-a-" + UUID.randomUUID());
        walletService.credit(userB, 1, expiry, "EARN", "txn-b-" + UUID.randomUUID());

        assertThat(walletService.walletOf(userA).available()).isEqualTo(1000);
        assertThat(walletService.walletOf(userB).available()).isEqualTo(1);
    }

    /**
     * Concurrency correctness test (ADR-08): many threads credit the SAME
     * user's wallet at once, each with a distinct source id (so idempotency
     * is not what's under test here - the FOR UPDATE row lock's ability to
     * prevent a lost update is). If the lock were missing or broken, two
     * concurrent "available = available + n" updates could interleave and
     * lose one of the increments; this test fails immediately if that
     * happens because the final total would be short.
     */
    @Test
    void concurrentCreditsToTheSameUserStayConsistent() throws Exception {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant expiry = CLOCK.instant().plus(365, ChronoUnit.DAYS);
        int threads = 50;
        long amountEach = 10;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<?>> futures = new java.util.ArrayList<>();

        for (int i = 0; i < threads; i++) {
            String sourceId = "txn-concurrent-" + i + "-" + UUID.randomUUID();
            futures.add(pool.submit(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                walletService.credit(userId, amountEach, expiry, "EARN", sourceId);
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        long expectedTotal = threads * amountEach;
        assertThat(walletService.walletOf(userId).available()).isEqualTo(expectedTotal);
        assertThat(coinLotRepository.sumRemaining(userId)).isEqualTo(expectedTotal);
        assertThat(coinLotRepository.countForUser(userId)).isEqualTo(threads);
    }

    @Test
    void expiringSoonReturnsOnlyLotsBeforeTheGivenInstantInFefoOrder() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant soon = CLOCK.instant().plus(10, ChronoUnit.DAYS);
        Instant later = CLOCK.instant().plus(400, ChronoUnit.DAYS);

        walletService.credit(userId, 10, later, "EARN", "txn-later-" + UUID.randomUUID());
        walletService.credit(userId, 20, soon, "EARN", "txn-soon-" + UUID.randomUUID());

        List<CoinLot> expiringWithin30Days = coinLotRepository.expiringSoon(userId, CLOCK.instant().plus(30, ChronoUnit.DAYS));

        assertThat(expiringWithin30Days).hasSize(1);
        assertThat(expiringWithin30Days.get(0).remaining()).isEqualTo(20);
    }
}
