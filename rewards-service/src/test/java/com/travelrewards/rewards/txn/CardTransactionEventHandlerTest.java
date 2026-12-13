package com.travelrewards.rewards.txn;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.commons.outbox.ProcessedMessageRepository;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.events.rewards.CoinsClawedBackPayload;
import com.travelrewards.events.rewards.CoinsCreditedPayload;
import com.travelrewards.events.rewards.RewardsEventTypes;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.rules.RewardCapUsageRepository;
import com.travelrewards.rewards.rules.RewardRuleRepository;
import com.travelrewards.rewards.rules.RuleCache;
import com.travelrewards.rewards.rules.RuleEngine;
import com.travelrewards.rewards.wallet.CoinLotAllocationRepository;
import com.travelrewards.rewards.wallet.CoinLotRepository;
import com.travelrewards.rewards.wallet.CoinReservation;
import com.travelrewards.rewards.wallet.CoinReservationRepository;
import com.travelrewards.rewards.wallet.ReservationService;
import com.travelrewards.rewards.wallet.Wallet;
import com.travelrewards.rewards.wallet.WalletRepository;
import com.travelrewards.rewards.wallet.WalletService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * End-to-end through the real handler against real Postgres. Expected coin
 * amounts come from the V003 seed rules and ADR-05 worked BY HAND at the
 * fixed clock 2026-06-15 (never by re-running the engine):
 * <ul>
 *   <li>AIRLINE 20,000 paise: travel-5x (EXCLUSIVE, top priority) alone: 5% = 1,000 paise = 10 coins</li>
 *   <li>DINING 50,000 paise: welcome-bonus +100 (priority 50) and base-1x 1% = 500 paise = 5 coins -> 105</li>
 *   <li>GROCERY 10,000 paise: base-1x 100 paise = 1 coin</li>
 *   <li>GROCERY 99 paise: 0.99 paise -> floors to 0 coins</li>
 * </ul>
 */
@Testcontainers
class CardTransactionEventHandlerTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-15T00:00:00Z"), ZoneOffset.UTC);
    static final Instant FAR_EXPIRY = CLOCK.instant().plus(365, ChronoUnit.DAYS);

    static HikariDataSource dataSource;
    static JdbcClient jdbc;
    static WalletService walletService;
    static ReservationService reservationService;
    static CardTransactionEventHandler handler;
    static CardTransactionEventHandler noRulesHandler;

    @BeforeAll
    static void wire() {
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(30);
        dataSource = new HikariDataSource(config);
        jdbc = JdbcClient.create(dataSource);

        WalletRepository walletRepository = new WalletRepository(jdbc);
        CoinLotRepository coinLotRepository = new CoinLotRepository(jdbc);
        CoinReservationRepository reservationRepository = new CoinReservationRepository(jdbc);
        CoinLotAllocationRepository allocationRepository = new CoinLotAllocationRepository(jdbc);
        LedgerAccountRepository ledgerAccountRepository = new LedgerAccountRepository(jdbc, CLOCK);
        LedgerService ledgerService = new LedgerService(jdbc, CLOCK);

        walletService = new WalletService(walletRepository, coinLotRepository, ledgerService, ledgerAccountRepository, CLOCK, dataSource);
        reservationService = new ReservationService(walletRepository, coinLotRepository, reservationRepository,
                allocationRepository, ledgerService, ledgerAccountRepository, CLOCK, dataSource);

        RuleCache ruleCache = new RuleCache(new RewardRuleRepository(jdbc));
        RewardCapUsageRepository capUsage = new RewardCapUsageRepository(jdbc);
        CardTransactionRepository txnRepository = new CardTransactionRepository(jdbc);
        UserCardProvisioner provisioner = new UserCardProvisioner(jdbc);
        OutboxRepository outbox = new OutboxRepository(jdbc);
        ProcessedMessageRepository processedMessages = new ProcessedMessageRepository(jdbc);

        EarnService earnService = new EarnService(new RuleEngine(ruleCache::rules, capUsage, CLOCK),
                walletService, reservationService, txnRepository, outbox, CLOCK, 12);
        handler = new CardTransactionEventHandler(txnRepository, processedMessages, provisioner, earnService, CLOCK, dataSource);

        EarnService noRulesEarnService = new EarnService(new RuleEngine(() -> List.of(), capUsage, CLOCK),
                walletService, reservationService, txnRepository, outbox, CLOCK, 12);
        noRulesHandler = new CardTransactionEventHandler(txnRepository, processedMessages, provisioner, noRulesEarnService, CLOCK, dataSource);
    }

    @AfterAll
    static void closePool() {
        dataSource.close();
    }

    // ---------- helpers ----------

    private static CardTransactionPayload payload(String category, long paise) {
        return new CardTransactionPayload("ext-" + UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "Test Merchant", "4511", category, paise, "INR");
    }

    private static EventEnvelope<CardTransactionPayload> env(String type, UUID eventId, CardTransactionPayload p) {
        return new EventEnvelope<>(eventId, type, 1, CLOCK.instant(), "card_transaction", p.cardId().toString(),
                null, null, "spend-simulator", p);
    }

    private static EventEnvelope<CardTransactionPayload> env(String type, CardTransactionPayload p) {
        return env(type, UUID.randomUUID(), p);
    }

    private Optional<String> statusOf(String externalTxnId) {
        return jdbc.sql("SELECT status FROM card_transactions WHERE external_txn_id = :e")
                .param("e", externalTxnId).query(String.class).optional();
    }

    private int count(String sql, Object param) {
        return jdbc.sql(sql).param("p", param).query(Integer.class).single();
    }

    private int earnDecisionCount(String externalTxnId) {
        return count("""
                SELECT COUNT(*)::int FROM earn_decisions e
                JOIN card_transactions t ON t.id = e.card_transaction_id
                WHERE t.external_txn_id = :p
                """, externalTxnId);
    }

    private List<String> outboxJson(UUID userId) {
        return jdbc.sql("SELECT payload::text FROM outbox WHERE aggregate_id = :p ORDER BY id")
                .param("p", userId.toString()).query(String.class).list();
    }

    private static EventEnvelope<CoinsCreditedPayload> parseCredited(String json) throws Exception {
        return EventJsonMapper.INSTANCE.readValue(json, new TypeReference<EventEnvelope<CoinsCreditedPayload>>() {});
    }

    private static EventEnvelope<CoinsClawedBackPayload> parseClawedBack(String json) throws Exception {
        return EventJsonMapper.INSTANCE.readValue(json, new TypeReference<EventEnvelope<CoinsClawedBackPayload>>() {});
    }

    // ---------- scenarios ----------

    @Test
    void firstAuthorizedProvisionsUserAndCardAndCreatesTheTransaction() {
        CardTransactionPayload p = payload("DINING", 50_000);
        UUID eventId = UUID.randomUUID();

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.AUTHORIZED, eventId, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(outcome.earn()).isNull();
        assertThat(statusOf(p.externalTxnId())).contains("AUTHORIZED");
        assertThat(jdbc.sql("SELECT email FROM users WHERE id = :p").param("p", p.userId()).query(String.class).single())
                .isEqualTo("provisioned+" + p.userId() + "@travelrewards.invalid");
        assertThat(jdbc.sql("SELECT password_hash FROM users WHERE id = :p").param("p", p.userId()).query(String.class).single())
                .isEqualTo("!PROVISIONED-NO-LOGIN");
        assertThat(jdbc.sql("SELECT last4 FROM cards WHERE id = :p").param("p", p.cardId()).query(String.class).single())
                .isEqualTo(p.cardId().toString().substring(0, 4));
        assertThat(jdbc.sql("SELECT network FROM cards WHERE id = :p").param("p", p.cardId()).query(String.class).single())
                .isEqualTo("SIMULATED");
        assertThat(count("SELECT COUNT(*)::int FROM card_transaction_events WHERE message_id = :p", eventId)).isEqualTo(1);
    }

    @Test
    void clearedCreditsCoinsWritesEarnDecisionsAndPublishesCoinsCreditedToTheOutbox() throws Exception {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        UUID clearedEventId = UUID.randomUUID();

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.CLEARED, clearedEventId, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(outcome.earn().totalCoins()).isEqualTo(10);
        assertThat(statusOf(p.externalTxnId())).contains("CLEARED");

        Wallet wallet = walletService.walletOf(p.userId());
        assertThat(wallet.available()).isEqualTo(10);
        assertThat(wallet.reserved()).isZero();

        assertThat(earnDecisionCount(p.externalTxnId())).isEqualTo(1);
        assertThat(jdbc.sql("""
                SELECT e.rule_id FROM earn_decisions e
                JOIN card_transactions t ON t.id = e.card_transaction_id
                WHERE t.external_txn_id = :p AND e.coins = 10 AND e.journal_id IS NOT NULL
                """).param("p", p.externalTxnId()).query(String.class).single()).isEqualTo("travel-5x");

        Instant expiresAt = jdbc.sql("SELECT expires_at FROM coin_lots WHERE user_id = :p")
                .param("p", p.userId()).query((rs, i) -> rs.getTimestamp("expires_at").toInstant()).single();
        assertThat(expiresAt).isEqualTo(Instant.parse("2027-06-15T00:00:00Z"));

        List<String> events = outboxJson(p.userId());
        assertThat(events).hasSize(1);
        EventEnvelope<CoinsCreditedPayload> credited = parseCredited(events.get(0));
        assertThat(credited.eventType()).isEqualTo(RewardsEventTypes.COINS_CREDITED);
        assertThat(credited.causationId()).isEqualTo(clearedEventId.toString());
        assertThat(credited.correlationId()).isEqualTo(p.externalTxnId());
        assertThat(credited.aggregateType()).isEqualTo("coin_wallet");
        assertThat(credited.aggregateId()).isEqualTo(p.userId().toString());
        assertThat(credited.producer()).isEqualTo("rewards-service");
        assertThat(credited.payload().coins()).isEqualTo(10);
        assertThat(credited.payload().expiresAt()).isEqualTo(Instant.parse("2027-06-15T00:00:00Z"));
        assertThat(credited.payload().contributions())
                .containsExactly(new CoinsCreditedPayload.Contribution("travel-5x", 1, 10));
        assertThat(count("SELECT COUNT(*)::int FROM outbox WHERE topic = :p", RewardsEventTypes.TOPIC)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void diningStacksWelcomeBonusAndBaseRate() {
        CardTransactionPayload p = payload("DINING", 50_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.CLEARED, p));

        assertThat(outcome.earn().totalCoins()).isEqualTo(105);
        assertThat(earnDecisionCount(p.externalTxnId())).isEqualTo(2); // one row per contribution
        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(105);
    }

    @Test
    void groceryTenThousandPaiseEarnsOneCoin() {
        CardTransactionPayload p = payload("GROCERY", 10_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.CLEARED, p));

        assertThat(outcome.earn().totalCoins()).isEqualTo(1);
        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(1);
    }

    @Test
    void groceryNinetyNinePaiseEarnsZeroAndPublishesNothing() {
        CardTransactionPayload p = payload("GROCERY", 99);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.CLEARED, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(outcome.earn().totalCoins()).isZero();
        assertThat(statusOf(p.externalTxnId())).contains("CLEARED");
        assertThat(walletService.walletOf(p.userId()).available()).isZero();
        assertThat(earnDecisionCount(p.externalTxnId())).isZero();
        assertThat(outboxJson(p.userId())).isEmpty();
    }

    @Test
    void clearedBeforeAuthorizedIsOutOfOrderWithNoSideEffectsThenAppliesOnceAuthorizedArrives() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        EventEnvelope<CardTransactionPayload> cleared = env(CardTransactionEventTypes.CLEARED, p);

        HandlingOutcome early = handler.handle(cleared);

        assertThat(early.result()).isEqualTo(TransitionResult.OUT_OF_ORDER);
        assertThat(statusOf(p.externalTxnId())).isEmpty();
        assertThat(count("SELECT COUNT(*)::int FROM users WHERE id = :p", p.userId())).isZero();
        assertThat(count("SELECT COUNT(*)::int FROM card_transaction_events WHERE message_id = :p", cleared.eventId())).isZero();
        assertThat(outboxJson(p.userId())).isEmpty();

        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        HandlingOutcome retried = handler.handle(cleared); // the SAME envelope, as a retry topic would redeliver it

        assertThat(retried.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(retried.earn().totalCoins()).isEqualTo(10);
        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(10);
    }

    @Test
    void duplicateClearedWithTheSameEventIdNeverDoubleCredits() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        EventEnvelope<CardTransactionPayload> cleared = env(CardTransactionEventTypes.CLEARED, p);

        HandlingOutcome first = handler.handle(cleared);
        HandlingOutcome second = handler.handle(cleared);

        assertThat(first.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(second.result()).isEqualTo(TransitionResult.DUPLICATE);
        assertThat(second.earn()).isNull();
        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(10);
        assertThat(earnDecisionCount(p.externalTxnId())).isEqualTo(1);
        assertThat(outboxJson(p.userId())).hasSize(1);
    }

    /**
     * Retention: once the dedupe row is purged, a very late redelivery of the same event is still refused,
     * by the transaction state machine, so processed_messages can be cleaned up safely.
     */
    @Test
    void aRedeliveryAfterItsDedupeRowWasPurgedStillNeverDoubleCredits() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        EventEnvelope<CardTransactionPayload> cleared = env(CardTransactionEventTypes.CLEARED, p);
        handler.handle(cleared);
        int purged = new com.travelrewards.commons.outbox.ProcessedMessageRepository(jdbc)
                .deleteProcessedBefore(java.time.Instant.parse("2999-01-01T00:00:00Z"));
        assertThat(purged).isGreaterThanOrEqualTo(2);

        HandlingOutcome late = handler.handle(cleared);

        assertThat(late.result()).isEqualTo(TransitionResult.DUPLICATE);
        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(10);
        assertThat(earnDecisionCount(p.externalTxnId())).isEqualTo(1);
        assertThat(outboxJson(p.userId())).hasSize(1);
    }

    @Test
    void duplicateClearedWithADifferentEventIdNeverDoubleCredits() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        handler.handle(env(CardTransactionEventTypes.CLEARED, p));

        HandlingOutcome again = handler.handle(env(CardTransactionEventTypes.CLEARED, p)); // new event id, same business event

        assertThat(again.result()).isEqualTo(TransitionResult.DUPLICATE);
        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(10);
        assertThat(earnDecisionCount(p.externalTxnId())).isEqualTo(1);
        assertThat(outboxJson(p.userId())).hasSize(1);
    }

    @Test
    void reversedEarnsNothing() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.REVERSED, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(outcome.earn()).isNull();
        assertThat(statusOf(p.externalTxnId())).contains("REVERSED");
        assertThat(walletService.walletOf(p.userId()).available()).isZero();
        assertThat(earnDecisionCount(p.externalTxnId())).isZero();
        assertThat(outboxJson(p.userId())).isEmpty();
    }

    @Test
    void clearedAfterReversedIsIllegalAndEarnsNothing() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        handler.handle(env(CardTransactionEventTypes.REVERSED, p));

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.CLEARED, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.ILLEGAL);
        assertThat(statusOf(p.externalTxnId())).contains("REVERSED");
        assertThat(walletService.walletOf(p.userId()).available()).isZero();
    }

    @Test
    void refundClawsBackTheEarnedCoinsAndPublishesCoinsClawedBack() throws Exception {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        handler.handle(env(CardTransactionEventTypes.CLEARED, p));
        UUID refundEventId = UUID.randomUUID();

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.REFUNDED, refundEventId, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(outcome.clawback().requested()).isEqualTo(10);
        assertThat(outcome.clawback().clawedBack()).isEqualTo(10);
        assertThat(outcome.clawback().shortfall()).isZero();
        assertThat(statusOf(p.externalTxnId())).contains("REFUNDED");
        assertThat(walletService.walletOf(p.userId()).available()).isZero();

        List<String> events = outboxJson(p.userId());
        assertThat(events).hasSize(2); // CoinsCredited, then CoinsClawedBack
        EventEnvelope<CoinsClawedBackPayload> clawed = parseClawedBack(events.get(1));
        assertThat(clawed.eventType()).isEqualTo(RewardsEventTypes.COINS_CLAWED_BACK);
        assertThat(clawed.causationId()).isEqualTo(refundEventId.toString());
        assertThat(clawed.correlationId()).isEqualTo(p.externalTxnId());
        assertThat(clawed.payload().requestedCoins()).isEqualTo(10);
        assertThat(clawed.payload().clawedBackCoins()).isEqualTo(10);
        assertThat(clawed.payload().shortfallCoins()).isZero();
    }

    @Test
    void refundAfterTheUserSpentCoinsClawsBackOnlyWhatRemainsAndReportsTheShortfall() throws Exception {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        handler.handle(env(CardTransactionEventTypes.CLEARED, p)); // 10 coins
        CoinReservation reservation = reservationService.reserve(p.userId(), 8, "booking-" + UUID.randomUUID(), FAR_EXPIRY);
        reservationService.commit(reservation.id()); // user spent 8 of 10

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.REFUNDED, p));

        assertThat(outcome.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(outcome.clawback().requested()).isEqualTo(10);
        assertThat(outcome.clawback().clawedBack()).isEqualTo(2);
        assertThat(outcome.clawback().shortfall()).isEqualTo(8);
        assertThat(walletService.walletOf(p.userId()).available()).isZero();

        EventEnvelope<CoinsClawedBackPayload> clawed = parseClawedBack(outboxJson(p.userId()).get(1));
        assertThat(clawed.payload().requestedCoins()).isEqualTo(10);
        assertThat(clawed.payload().clawedBackCoins()).isEqualTo(2);
        assertThat(clawed.payload().shortfallCoins()).isEqualTo(8);
    }

    @Test
    void refundWhenNothingWasEarnedPublishesNothingAndReturnsNullClawback() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        noRulesHandler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        HandlingOutcome cleared = noRulesHandler.handle(env(CardTransactionEventTypes.CLEARED, p));
        assertThat(cleared.earn().totalCoins()).isZero();

        HandlingOutcome refund = noRulesHandler.handle(env(CardTransactionEventTypes.REFUNDED, p));

        assertThat(refund.result()).isEqualTo(TransitionResult.APPLIED);
        assertThat(refund.clawback()).isNull();
        assertThat(statusOf(p.externalTxnId())).contains("REFUNDED");
        assertThat(outboxJson(p.userId())).isEmpty();
    }

    @Test
    void anEventIdReusedByADifferentTransactionIsDuplicateAndRollsBackCleanly() {
        CardTransactionPayload first = payload("AIRLINE", 20_000);
        CardTransactionPayload second = payload("AIRLINE", 20_000);
        UUID sharedEventId = UUID.randomUUID();
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, sharedEventId, first));

        HandlingOutcome outcome = handler.handle(env(CardTransactionEventTypes.AUTHORIZED, sharedEventId, second));

        assertThat(outcome.result()).isEqualTo(TransitionResult.DUPLICATE);
        assertThat(statusOf(second.externalTxnId())).isEmpty();
        assertThat(count("SELECT COUNT(*)::int FROM users WHERE id = :p", second.userId())).isZero();
        assertThat(statusOf(first.externalTxnId())).contains("AUTHORIZED");
        assertThat(count("SELECT COUNT(*)::int FROM card_transaction_events WHERE message_id = :p", sharedEventId)).isEqualTo(1);
    }

    @Test
    void unknownEventTypeThrowsBeforeAnyDatabaseWork() {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        EventEnvelope<CardTransactionPayload> bogus = env("card.transaction.bogus", p);

        assertThatThrownBy(() -> handler.handle(bogus)).isInstanceOf(IllegalArgumentException.class);

        assertThat(statusOf(p.externalTxnId())).isEmpty();
        assertThat(count("SELECT COUNT(*)::int FROM users WHERE id = :p", p.userId())).isZero();
        assertThat(count("SELECT COUNT(*)::int FROM card_transaction_events WHERE message_id = :p", bogus.eventId())).isZero();
    }

    @Test
    void twentyThreadsHandlingTheSameClearedEventCreditExactlyOnce() throws Exception {
        CardTransactionPayload p = payload("AIRLINE", 20_000);
        handler.handle(env(CardTransactionEventTypes.AUTHORIZED, p));
        EventEnvelope<CardTransactionPayload> cleared = env(CardTransactionEventTypes.CLEARED, p);

        int threads = 20; // pool size == barrier parties, or the barrier never trips
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<TransitionResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await();
                    return handler.handle(cleared).result();
                }));
            }
            int applied = 0;
            int duplicate = 0;
            for (Future<TransitionResult> f : futures) {
                TransitionResult r = f.get();
                if (r == TransitionResult.APPLIED) {
                    applied++;
                } else if (r == TransitionResult.DUPLICATE) {
                    duplicate++;
                }
            }
            assertThat(applied).isEqualTo(1);
            assertThat(duplicate).isEqualTo(19);
        } finally {
            pool.shutdownNow();
        }

        assertThat(walletService.walletOf(p.userId()).available()).isEqualTo(10);
        assertThat(earnDecisionCount(p.externalTxnId())).isEqualTo(1);
        assertThat(outboxJson(p.userId())).hasSize(1);
    }
}
