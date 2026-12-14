package com.travelrewards.rewards.wallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.InsufficientBalanceException;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.testsupport.TestUsers;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class ReservationServiceTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static HikariDataSource dataSource;
    static JdbcClient jdbcClient;
    static WalletService walletService;
    static ReservationService reservationService;
    static CoinLotRepository coinLotRepository;
    static CoinLotAllocationRepository allocationRepository;
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    static final Instant FAR_EXPIRY = CLOCK.instant().plus(365, ChronoUnit.DAYS);

    @BeforeAll
    static void migrateAndConnect() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        // A pooled DataSource, not DriverManagerDataSource: this test fires up
        // to 200 concurrent transactions, each opening a connection via
        // TransactionTemplate/DataSourceTransactionManager. DriverManagerDataSource
        // opens one brand-new physical connection per request with no cap,
        // which blows past Postgres's default max_connections=100 under this
        // much concurrency ("sorry, too many clients already"). HikariCP
        // (Spring Boot's own default pool, already on the classpath via
        // spring-boot-starter-jdbc) bounds and reuses connections instead.
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(50); // comfortably under Postgres's default 100-connection cap
        dataSource = new HikariDataSource(config);
        jdbcClient = JdbcClient.create(dataSource);

        WalletRepository walletRepository = new WalletRepository(jdbcClient);
        coinLotRepository = new CoinLotRepository(jdbcClient);
        CoinReservationRepository reservationRepository = new CoinReservationRepository(jdbcClient);
        allocationRepository = new CoinLotAllocationRepository(jdbcClient);
        LedgerAccountRepository ledgerAccountRepository = new LedgerAccountRepository(jdbcClient, CLOCK);
        LedgerService ledgerService = new LedgerService(jdbcClient, CLOCK);

        walletService = new WalletService(walletRepository, coinLotRepository, ledgerService, ledgerAccountRepository, CLOCK, dataSource);
        reservationService = new ReservationService(
                walletRepository, coinLotRepository, reservationRepository, allocationRepository,
                ledgerService, ledgerAccountRepository, CLOCK, dataSource);
    }

    @AfterAll
    static void closePool() {
        dataSource.close();
    }

    private UUID newFundedUser(long coins) {
        UUID userId = TestUsers.insert(jdbcClient);
        walletService.credit(userId, coins, FAR_EXPIRY, "EARN", "seed-" + UUID.randomUUID());
        return userId;
    }

    @Test
    void reserveMovesCoinsFromAvailableToReservedAndRecordsAllocation() {
        UUID userId = newFundedUser(500);
        String bookingRef = "booking-" + UUID.randomUUID();

        CoinReservation reservation = reservationService.reserve(userId, 200, bookingRef, FAR_EXPIRY);

        assertThat(reservation.status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(reservation.amount()).isEqualTo(200);

        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(300);
        assertThat(wallet.reserved()).isEqualTo(200);

        List<CoinLotAllocation> allocations = allocationRepository.forReservation(reservation.id());
        assertThat(allocations).hasSize(1);
        assertThat(allocations.get(0).amount()).isEqualTo(200);
    }

    @Test
    void reserveFefoSplitsAcrossMultipleLotsWhenOneLotIsNotEnough() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant soon = CLOCK.instant().plus(10, ChronoUnit.DAYS);
        Instant later = CLOCK.instant().plus(400, ChronoUnit.DAYS);
        walletService.credit(userId, 100, soon, "EARN", "lot-soon-" + UUID.randomUUID());
        walletService.credit(userId, 100, later, "EARN", "lot-later-" + UUID.randomUUID());

        CoinReservation reservation = reservationService.reserve(userId, 150, "booking-" + UUID.randomUUID(), FAR_EXPIRY);

        List<CoinLotAllocation> allocations = allocationRepository.forReservation(reservation.id());
        assertThat(allocations).hasSize(2); // 100 from the soon-expiring lot, 50 from the later one
        long totalAllocated = allocations.stream().mapToLong(CoinLotAllocation::amount).sum();
        assertThat(totalAllocated).isEqualTo(150);
    }

    @Test
    void reservingTwiceWithTheSameBookingRefIsIdempotent() {
        UUID userId = newFundedUser(500);
        String bookingRef = "booking-dup-" + UUID.randomUUID();

        CoinReservation first = reservationService.reserve(userId, 200, bookingRef, FAR_EXPIRY);
        CoinReservation second = reservationService.reserve(userId, 200, bookingRef, FAR_EXPIRY);

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(walletService.walletOf(userId).reserved()).isEqualTo(200); // not 400
    }

    @Test
    void reservingMoreThanAvailableThrowsAndChangesNothing() {
        UUID userId = newFundedUser(100);
        Wallet before = walletService.walletOf(userId);

        assertThatThrownBy(() -> reservationService.reserve(userId, 101, "booking-" + UUID.randomUUID(), FAR_EXPIRY))
                .isInstanceOf(InsufficientBalanceException.class);

        Wallet after = walletService.walletOf(userId);
        assertThat(after.available()).isEqualTo(before.available());
        assertThat(after.reserved()).isEqualTo(before.reserved());
    }

    @Test
    void commitPostsRedeemJournalAndMovesCoinsOutOfReserved() {
        UUID userId = newFundedUser(500);
        CoinReservation reservation = reservationService.reserve(userId, 200, "booking-" + UUID.randomUUID(), FAR_EXPIRY);

        reservationService.commit(reservation.id());

        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(300); // unchanged by commit - already moved at reserve time
        assertThat(wallet.reserved()).isEqualTo(0); // gone, permanently spent
        assertThat(reservationService.find(reservation.id()).status()).isEqualTo(ReservationStatus.COMMITTED);
    }

    @Test
    void committingTwiceIsIdempotent() {
        UUID userId = newFundedUser(500);
        CoinReservation reservation = reservationService.reserve(userId, 200, "booking-" + UUID.randomUUID(), FAR_EXPIRY);

        reservationService.commit(reservation.id());
        reservationService.commit(reservation.id()); // retried saga step

        assertThat(walletService.walletOf(userId).reserved()).isEqualTo(0); // not negative
        assertThat(reservationService.find(reservation.id()).status()).isEqualTo(ReservationStatus.COMMITTED);
    }

    @Test
    void releaseAfterCommitIsRejected() {
        UUID userId = newFundedUser(500);
        CoinReservation reservation = reservationService.reserve(userId, 200, "booking-" + UUID.randomUUID(), FAR_EXPIRY);
        reservationService.commit(reservation.id());

        assertThatThrownBy(() -> reservationService.release(reservation.id()))
                .isInstanceOf(ConflictException.class);
    }

    @Test
    void releaseRestoresExactLotsAndWalletBalances() {
        UUID userId = TestUsers.insert(jdbcClient);
        Instant soon = CLOCK.instant().plus(10, ChronoUnit.DAYS);
        Instant later = CLOCK.instant().plus(400, ChronoUnit.DAYS);
        walletService.credit(userId, 100, soon, "EARN", "lot-soon-" + UUID.randomUUID());
        walletService.credit(userId, 100, later, "EARN", "lot-later-" + UUID.randomUUID());

        long beforeSumRemaining = coinLotRepository.sumRemaining(userId);
        CoinReservation reservation = reservationService.reserve(userId, 150, "booking-" + UUID.randomUUID(), FAR_EXPIRY);
        assertThat(coinLotRepository.sumRemaining(userId)).isEqualTo(beforeSumRemaining - 150);

        reservationService.release(reservation.id());

        assertThat(coinLotRepository.sumRemaining(userId)).isEqualTo(beforeSumRemaining); // exactly restored
        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(200);
        assertThat(wallet.reserved()).isEqualTo(0);
        assertThat(reservationService.find(reservation.id()).status()).isEqualTo(ReservationStatus.RELEASED);
    }

    @Test
    void releasingTwiceIsIdempotent() {
        UUID userId = newFundedUser(500);
        CoinReservation reservation = reservationService.reserve(userId, 200, "booking-" + UUID.randomUUID(), FAR_EXPIRY);

        reservationService.release(reservation.id());
        reservationService.release(reservation.id()); // retried compensation

        assertThat(walletService.walletOf(userId).available()).isEqualTo(500); // not 700
    }

    @Test
    void clawbackTakesExactlyWhatWasRequestedWhenAvailable() {
        UUID userId = newFundedUser(500);

        ClawbackResult result = reservationService.clawback(userId, 300, "refund-" + UUID.randomUUID());

        assertThat(result.clawedBack()).isEqualTo(300);
        assertThat(result.shortfall()).isEqualTo(0);
        assertThat(result.hasShortfall()).isFalse();
        assertThat(walletService.walletOf(userId).available()).isEqualTo(200);
    }

    @Test
    void clawbackMoreThanAvailableTakesWhatItCanAndReportsShortfallNeverGoingNegative() {
        UUID userId = newFundedUser(100);

        ClawbackResult result = reservationService.clawback(userId, 300, "refund-" + UUID.randomUUID());

        assertThat(result.clawedBack()).isEqualTo(100);
        assertThat(result.shortfall()).isEqualTo(200);
        assertThat(result.hasShortfall()).isTrue();
        assertThat(walletService.walletOf(userId).available()).isEqualTo(0); // never negative
    }

    @Test
    void clawbackIsIdempotentPerSourceId() {
        UUID userId = newFundedUser(500);
        String sourceId = "refund-dup-" + UUID.randomUUID();

        reservationService.clawback(userId, 200, sourceId);
        reservationService.clawback(userId, 200, sourceId); // retried

        assertThat(walletService.walletOf(userId).available()).isEqualTo(300); // not 100
    }

    /**
     * The headline concurrency test (ADR-08, build plan S6): 200 parallel
     * reserve attempts against a wallet with exactly enough for 50 of them.
     * The wallet row lock must serialize every attempt so exactly 50 succeed
     * and the other 150 fail cleanly with InsufficientBalanceException -
     * never a partial reserve, never an oversold wallet. If the lock were
     * missing or broken, more than 50 could succeed (a lost-update race) or
     * the final totals could be inconsistent.
     */
    @Test
    void twoHundredParallelReservesOnBalanceForExactlyFiftySucceedExactlyFifty() throws Exception {
        UUID userId = newFundedUser(50);
        int attempts = 200;

        // Pool size MUST equal the barrier's party count: a CyclicBarrier only
        // trips once every party has called await(), so if fewer threads exist
        // than parties, later-queued tasks can never reach the barrier and
        // earlier ones block forever waiting for them - a hang, not a failure.
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CyclicBarrier barrier = new CyclicBarrier(attempts);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficientBalance = new AtomicInteger();
        List<Future<?>> futures = new java.util.ArrayList<>();

        for (int i = 0; i < attempts; i++) {
            String bookingRef = "booking-race-" + i + "-" + UUID.randomUUID();
            futures.add(pool.submit(() -> {
                try {
                    barrier.await();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                try {
                    reservationService.reserve(userId, 1, bookingRef, FAR_EXPIRY);
                    succeeded.incrementAndGet();
                } catch (InsufficientBalanceException e) {
                    insufficientBalance.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(succeeded.get()).isEqualTo(50);
        assertThat(insufficientBalance.get()).isEqualTo(150);

        Wallet finalWallet = walletService.walletOf(userId);
        assertThat(finalWallet.available()).isEqualTo(0);
        assertThat(finalWallet.reserved()).isEqualTo(50);
    }

    /**
     * Regression (S11 audit): commit and release racing on the same
     * reservation. Exactly one may win, and the ledger must agree with the
     * wallet afterwards (invariant 3). Before the fix, commit posted the
     * REDEEM journal before its guarded status change, so a losing commit
     * left a REDEEM journal for coins that release had already returned.
     */
    @Test
    void commitRacingReleaseNeverLeavesTheLedgerAndWalletApart() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 100; i++) {
                UUID userId = newFundedUser(10);
                CoinReservation reservation = reservationService.reserve(userId, 10, "race-" + UUID.randomUUID(), FAR_EXPIRY);
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> commit = pool.submit(() -> race(barrier, () -> reservationService.commit(reservation.id())));
                Future<?> release = pool.submit(() -> race(barrier, () -> reservationService.release(reservation.id())));
                commit.get();
                release.get();

                Wallet wallet = walletService.walletOf(userId);
                long ledger = jdbcClient.sql("""
                        SELECT COALESCE(SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END), 0)
                        FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id WHERE a.code = :code
                        """).param("code", "USER:" + userId + ":COINS").query(Long.class).single();
                ReservationStatus status = reservationService.find(reservation.id()).status();
                assertThat(status).isIn(ReservationStatus.COMMITTED, ReservationStatus.RELEASED);
                assertThat(wallet.reserved()).isZero();
                assertThat(wallet.available() + wallet.reserved()).as("iteration %d (%s)", i, status).isEqualTo(ledger);
                assertThat(wallet.available()).isEqualTo(status == ReservationStatus.COMMITTED ? 0 : 10);
            }
        } finally {
            pool.shutdown();
        }
    }

    private static void race(CyclicBarrier barrier, Runnable action) {
        try {
            barrier.await();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        try {
            action.run();
        } catch (com.travelrewards.commons.error.ConflictException expected) {
            // the loser of the race may see the winner's final state
        }
    }

    /** Regression (S13 fix): a RESERVED reservation past its TTL could be committed if the sweeper had not run yet. */
    @Test
    void commitAfterTheTtlIsRefusedEvenBeforeTheSweeperRuns() {
        UUID userId = newFundedUser(100);
        CoinReservation reservation = reservationService.reserve(userId, 40, "booking-" + UUID.randomUUID(), CLOCK.instant());

        assertThatThrownBy(() -> reservationService.commit(reservation.id()))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("expired");
        assertThat(reservationService.find(reservation.id()).status()).isEqualTo(ReservationStatus.RESERVED);
        assertThat(walletService.walletOf(userId).reserved()).isEqualTo(40);

        assertThat(reservationService.expire(reservation.id())).isTrue();
        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(100);
        assertThat(wallet.reserved()).isZero();
    }

    // --- S20: release by booking_ref (saga compensation without the reservation id) ---

    @Test
    void releaseByBookingRefReleasesAReservedOneAndIsIdempotent() {
        UUID userId = newFundedUser(500);
        String ref = "booking-rbr-" + UUID.randomUUID();
        reservationService.reserve(userId, 200, ref, FAR_EXPIRY);

        var first = reservationService.releaseByBookingRef(ref);
        var second = reservationService.releaseByBookingRef(ref);

        assertThat(first.outcome()).isEqualTo(ReservationService.ReleaseByRefOutcome.RELEASED);
        assertThat(first.reservation()).get().extracting(CoinReservation::status).isEqualTo(ReservationStatus.RELEASED);
        assertThat(second.outcome()).isEqualTo(ReservationService.ReleaseByRefOutcome.ALREADY_RELEASED);
        assertThat(walletService.walletOf(userId).available()).isEqualTo(500);
        assertThat(walletService.walletOf(userId).reserved()).isZero();
    }

    @Test
    void releasingAnUnknownBookingRefLeavesATombstoneThatRefusesALateReserve() {
        UUID userId = newFundedUser(500);
        String ref = "booking-late-" + UUID.randomUUID();

        assertThat(reservationService.releaseByBookingRef(ref).outcome())
                .isEqualTo(ReservationService.ReleaseByRefOutcome.NOTHING_TO_RELEASE);
        assertThatThrownBy(() -> reservationService.reserve(userId, 200, ref, FAR_EXPIRY))
                .isInstanceOf(ConflictException.class).hasMessageContaining("released");
        assertThat(walletService.walletOf(userId).available()).isEqualTo(500);
        assertThat(reservationService.releaseByBookingRef(ref).outcome())
                .isEqualTo(ReservationService.ReleaseByRefOutcome.NOTHING_TO_RELEASE);
    }

    /** Regression for the S20 change: an EXPIRED reservation is already released, so releasing it again is a no-op. */
    @Test
    void releasingAnExpiredReservationIsANoOpNotAConflict() {
        UUID userId = newFundedUser(500);
        String ref = "booking-exp-" + UUID.randomUUID();
        CoinReservation r = reservationService.reserve(userId, 200, ref, FAR_EXPIRY);
        assertThat(reservationService.expire(r.id())).isTrue();

        reservationService.release(r.id());
        assertThat(reservationService.releaseByBookingRef(ref).outcome())
                .isEqualTo(ReservationService.ReleaseByRefOutcome.ALREADY_RELEASED);
        assertThat(reservationService.find(r.id()).status()).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(walletService.walletOf(userId).available()).isEqualTo(500);
    }

    @Test
    void releaseByBookingRefRefusesACommittedReservation() {
        UUID userId = newFundedUser(500);
        String ref = "booking-com-" + UUID.randomUUID();
        CoinReservation r = reservationService.reserve(userId, 200, ref, FAR_EXPIRY);
        reservationService.commit(r.id());
        assertThatThrownBy(() -> reservationService.releaseByBookingRef(ref))
                .isInstanceOf(ConflictException.class).hasMessageContaining("COMMITTED");
        assertThat(walletService.walletOf(userId).available()).isEqualTo(300);
    }

    /**
     * A late reserve racing the saga's compensation, 200 times. Either the release saw the
     * reservation and released it, or it left a tombstone and the reserve was refused. Never a
     * RESERVED reservation left behind after the release returned. Break-it: without the advisory
     * lock in reserve, a reserve can insert between the release's lookup and its tombstone, and an
     * orphan RESERVED reservation survives.
     */
    @Test
    void aLateReserveRacingReleaseByRefNeverLeavesAnOrphan() throws Exception {
        UUID userId = newFundedUser(100_000);
        int iterations = 200;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        int tombstoned = 0;
        int released = 0;
        try {
            for (int i = 0; i < iterations; i++) {
                String ref = "booking-race-" + UUID.randomUUID();
                Future<Boolean> reserve = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        reservationService.reserve(userId, 10, ref, FAR_EXPIRY);
                        return true;
                    } catch (ConflictException e) {
                        return false;
                    }
                });
                Future<ReservationService.ReleaseByRefResult> release = pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return reservationService.releaseByBookingRef(ref);
                });
                boolean reserved = reserve.get(10, TimeUnit.SECONDS);
                ReservationService.ReleaseByRefOutcome outcome = release.get(10, TimeUnit.SECONDS).outcome();
                if (reserved) {
                    assertThat(outcome).as("iteration %d", i).isEqualTo(ReservationService.ReleaseByRefOutcome.RELEASED);
                    released++;
                } else {
                    assertThat(outcome).as("iteration %d", i).isEqualTo(ReservationService.ReleaseByRefOutcome.NOTHING_TO_RELEASE);
                    tombstoned++;
                }
                assertThat(jdbcClient.sql("SELECT COUNT(*)::int FROM coin_reservations WHERE booking_ref = :r AND status = 'RESERVED'")
                        .param("r", ref).query(Integer.class).single()).as("iteration %d: orphan", i).isZero();
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.printf("reserve-vs-release-by-ref: %d released, %d tombstoned of %d%n", released, tombstoned, iterations);
        assertThat(walletService.walletOf(userId).available()).isEqualTo(100_000);
        assertThat(walletService.walletOf(userId).reserved()).isZero();
    }

    // --- refunds (S27 cancellation) ---

    private long ledgerBalance(UUID userId) {
        return jdbcClient.sql("""
                SELECT COALESCE(SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END), 0)
                FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id WHERE a.code = :code
                """).param("code", "USER:" + userId + ":COINS").query(Long.class).single();
    }

    @Test
    void refundGivesACommittedRedemptionBackToTheExactLotsItCameFrom() {
        UUID userId = TestUsers.insert(jdbcClient);
        walletService.credit(userId, 100, CLOCK.instant().plus(10, ChronoUnit.DAYS), "EARN", "lot-soon-" + UUID.randomUUID());
        walletService.credit(userId, 100, CLOCK.instant().plus(400, ChronoUnit.DAYS), "EARN", "lot-later-" + UUID.randomUUID());
        String ref = "booking-refund-" + UUID.randomUUID();
        CoinReservation r = reservationService.reserve(userId, 150, ref, FAR_EXPIRY);
        reservationService.commit(r.id());
        assertThat(ledgerBalance(userId)).isEqualTo(50);

        ReservationService.RefundResult first = reservationService.refundByBookingRef(ref);
        ReservationService.RefundResult again = reservationService.refundByBookingRef(ref); // retried saga step

        assertThat(first.outcome()).isEqualTo(ReservationService.RefundOutcome.REFUNDED);
        assertThat(again.outcome()).isEqualTo(ReservationService.RefundOutcome.ALREADY_REFUNDED);
        assertThat(reservationService.find(r.id()).status()).isEqualTo(ReservationStatus.REFUNDED);
        Wallet wallet = walletService.walletOf(userId);
        assertThat(wallet.available()).isEqualTo(200);
        assertThat(wallet.reserved()).isZero();
        assertThat(coinLotRepository.sumRemaining(userId)).isEqualTo(200);
        assertThat(ledgerBalance(userId)).isEqualTo(200);
        assertThat(jdbcClient.sql("SELECT COUNT(*)::int FROM ledger_journals WHERE source_type = 'REDEEM_REFUND' AND source_id = :r")
                .param("r", ref).query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void onlyACommittedReservationCanBeRefunded() {
        UUID userId = newFundedUser(500);
        String reserved = "booking-refund-res-" + UUID.randomUUID();
        reservationService.reserve(userId, 100, reserved, FAR_EXPIRY);
        String released = "booking-refund-rel-" + UUID.randomUUID();
        reservationService.release(reservationService.reserve(userId, 100, released, FAR_EXPIRY).id());

        assertThatThrownBy(() -> reservationService.refundByBookingRef(reserved))
                .isInstanceOf(ConflictException.class).hasMessageContaining("RESERVED");
        assertThatThrownBy(() -> reservationService.refundByBookingRef(released))
                .isInstanceOf(ConflictException.class).hasMessageContaining("RELEASED");
        assertThatThrownBy(() -> reservationService.refundByBookingRef("booking-never-" + UUID.randomUUID()))
                .isInstanceOf(com.travelrewards.commons.error.NotFoundException.class);
        assertThat(walletService.walletOf(userId).available()).isEqualTo(400);
        assertThat(walletService.walletOf(userId).reserved()).isEqualTo(100);
    }

    /**
     * Two refunds of one booking racing (a saga step re-run after a lost lease), 100 times: the
     * coins come back once, and the loser answers ALREADY_REFUNDED. Break-it: without the booking_ref
     * and wallet locks the loser decides on a stale read and fails with "is COMMITTED, cannot refund";
     * the COMMITTED -> REFUNDED guard (and behind it the ledger's unique source key) still stops a
     * second credit.
     */
    @Test
    void racingRefundsGiveTheCoinsBackOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 100; i++) {
                UUID userId = newFundedUser(10);
                String ref = "refund-race-" + UUID.randomUUID();
                reservationService.commit(reservationService.reserve(userId, 10, ref, FAR_EXPIRY).id());
                CyclicBarrier barrier = new CyclicBarrier(2);
                List<Future<ReservationService.RefundOutcome>> both = List.of(
                        pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return reservationService.refundByBookingRef(ref).outcome(); }),
                        pool.submit(() -> { barrier.await(10, TimeUnit.SECONDS); return reservationService.refundByBookingRef(ref).outcome(); }));
                List<ReservationService.RefundOutcome> outcomes = new java.util.ArrayList<>();
                for (Future<ReservationService.RefundOutcome> f : both) {
                    outcomes.add(f.get(10, TimeUnit.SECONDS));
                }
                assertThat(outcomes).as("iteration %d", i).containsExactlyInAnyOrder(
                        ReservationService.RefundOutcome.REFUNDED, ReservationService.RefundOutcome.ALREADY_REFUNDED);
                assertThat(walletService.walletOf(userId).available()).as("iteration %d", i).isEqualTo(10);
                assertThat(ledgerBalance(userId)).as("iteration %d", i).isEqualTo(10);
                assertThat(coinLotRepository.sumRemaining(userId)).as("iteration %d", i).isEqualTo(10);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
