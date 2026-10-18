# STATE.md (after S9)

## Modules
- platform-commons   Spring-context/web/jdbc library                                   package com.travelrewards.commons
- events-contract    Event envelope, payloads, schema validation (S8, extended S9)     package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db (ledger, wallet, reservations, rules, txn state machine) package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db (V001 only; no platform-commons dependency yet)  package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db (V001 only)                       package com.travelrewards.payment
- spend-simulator    CLI: generates + publishes card-txn events to Kafka                package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16, Kafka (KRaft). Testcontainers only (never H2, never a Kafka mock). No new third-party dependencies in S9.
rewards-service now depends on platform-commons AND events-contract (both 0.1.0-SNAPSHOT). events-contract is not in ~/.m2, so build with the reactor:
`mvn -pl events-contract,platform-commons,rewards-service test` (or `mvn -pl rewards-service -am test`).

## Settled rules (do not re-ask)
Money = long paise; 1 coin = Rs 1 = 100 paise (RateBps floors paise->coins since the S9 fix). FEFO lots. Lock order: txn advisory lock -> wallet row -> lot rows. Clawback = min(requested, available), shortfall reported. Caps apply to every action type; only MONTH caps. Stacking: top-priority matching rule decides (EXCLUSIVE alone, else sum ADDITIVE), ties by ruleId ASC. effective_from inclusive, effective_to exclusive.
Conventions: explicit RowMapper for UUID (rs.getObject); bind java.sql.Timestamp not Instant; COUNT(*)::int; programmatic TransactionTemplate over DataSourceTransactionManager (nested templates on the same DataSource join the outer tx); >~80 concurrent tx need HikariDataSource (max <= 50); CyclicBarrier parties == pool size; Kafka tests use org.testcontainers.containers.KafkaContainer with confluentinc/cp-kafka:7.6.1; static Kafka container shares topics (assert "my messages are present"); Docker Desktop must be running.

## events-contract (com.travelrewards.events)
```
EventEnvelope<T>   record(eventId UUID, eventType, eventVersion int>=1, occurredAt Instant, aggregateType, aggregateId, correlationId, causationId, producer, payload)
EventJsonMapper    INSTANCE: snake_case, NON_NULL on write, unknown fields tolerated, JavaTimeModule, dates as ISO strings
cardtxn/   CardTransactionPayload(externalTxnId, cardId UUID, userId UUID, merchantName, mcc, category, amountPaise long, currency)
           CardTransactionEventTypes: AUTHORIZED/CLEARED/REVERSED/REFUNDED = "card.transaction.<x>"
rewards/   (S9, new)
           RewardsEventTypes: TOPIC "rewards.events.v1", COINS_CREDITED "rewards.coins.credited", COINS_CLAWED_BACK "rewards.coins.clawed_back"
           CoinsCreditedPayload(UUID userId, String externalTxnId, long coins, Instant expiresAt, List<Contribution>) ; nested Contribution(ruleId, ruleVersion, coins)
           CoinsClawedBackPayload(UUID userId, String externalTxnId, long requestedCoins, long clawedBackCoins, long shortfallCoins)
validation/ EventSchemaValidator, SchemaValidationException (hand-rolled; not yet wired into any consumer)
```

## platform-commons (com.travelrewards.commons) - unchanged
`Money` (long minor, percentBps floors), `Ids.newId(Clock)` UUIDv7, `TimeConfig`, error types (`DomainException`, `ConflictException`, `InsufficientBalanceException`, `NotFoundException`, `ValidationException`, `GlobalExceptionHandler`), `CorrelationIdFilter`, `OutboxRepository.append(OutboxRecord)` (+existsByEventId, countUnpublished), `OutboxRecord(eventId, topic, aggregateType, aggregateId, payloadJson[, headersJson])`, `ProcessedMessageRepository.tryInsert`, `IdempotencyService`, `RequestHasher`.

## rewards-service package layout
```
config/   JdbcClientConfig (JdbcClient bean)
ledger/   Journal, Entry, LedgerAccount(+Repository: userCoinsAccount(userId), systemAccount(code,type)), LedgerService.post/tryPost(Journal) idempotent by (source_type, source_id)
wallet/   WalletRepository (lockForUpdate, find, increment/decrement/move...), CoinLotRepository, CoinReservationRepository, CoinLotAllocationRepository,
          WalletService.credit(userId, coins, expiresAt, sourceType, sourceId) -> journalId ; walletOf(userId)
          ReservationService.reserve(userId, amount, bookingRef, expiresAt) / commit(reservationId) / release(reservationId) / clawback(userId, requested, sourceId) -> ClawbackResult(userId, requested, clawedBack, shortfall)
rules/    RewardRule, Condition(s), Operator, sealed RewardAction {RateBps(bps), FlatCoins(n)}, RuleEngine(Supplier<List<RewardRule>>, RewardCapUsageRepository, Clock).evaluate(TxnContext, userId) -> EarnDecision(totalCoins, List<RuleContribution(ruleId, ruleVersion, coins)>),
          RuleCache(RewardRuleRepository) .rules()/.refresh(), RewardCapUsageRepository.tryConsume, TxnContext(category, amountPaise, mcc)
txn/      (S9, new)
  TxnStatus {AUTHORIZED, CLEARED, REVERSED, REFUNDED, DECLINED}
  TxnEventType {AUTHORIZED, CLEARED, REVERSED, REFUNDED}; wireName(); static fromWireName(String) throws IllegalArgumentException (null/unknown)
  TransitionResult {APPLIED, DUPLICATE, OUT_OF_ORDER, ILLEGAL}
  TxnTransitions.decide(TxnStatus currentOrNull, TxnEventType) -> Decision(result, next)   pure
  CardTransactionRecord(id, externalTxnId, cardId, userId, merchantName, mcc, category, amountPaise, currency, status, version).withStatus(s)
  CardTransactionRepository(JdbcClient): lockTransactionId, findForUpdate, insertAuthorized(id, payload, authorizedAt), updateStatus, markCleared, recordEvent(...)->boolean, insertEarnDecision, sumEarnedCoins
  UserCardProvisioner(JdbcClient).ensureExists(userId, cardId)      SIMULATION-ONLY
  EarnService(RuleEngine, WalletService, ReservationService, CardTransactionRepository, OutboxRepository, Clock, int coinExpiryMonths): earn(txn, causationEventId)->EarnDecision ; refund(txn, causationEventId)->ClawbackResult|null   (no own transaction: must run inside the handler's)
  HandlingOutcome(TransitionResult result, EarnDecision earn, ClawbackResult clawback) ; HandlingOutcome.of(result)
  CardTransactionEventHandler(CardTransactionRepository, UserCardProvisioner, EarnService, Clock, DataSource).handle(EventEnvelope<CardTransactionPayload>) -> HandlingOutcome   ONE transaction
```
**S10 contract:** call `handle`, ack on APPLIED/DUPLICATE, retry topic on OUT_OF_ORDER, DLQ on ILLEGAL; `IllegalArgumentException` (unknown type) = poison -> DLQ; any other exception = transient -> in-process retry. The handler is not yet a Spring bean: S10 must wire it (repositories/services are plain objects, as in the tests).

## DB / Flyway
rewards: V001 (outbox, processed_messages, idempotency_keys), V002 (full rewards schema), V003 (3 seed rules: travel-5x, base-1x, welcome-bonus). No new migration in S9. booking/payment: V001 only.
Seed outcomes at clock 2026-06-15: AIRLINE 20,000p -> 10 coins; DINING 50,000p -> 105; GROCERY 10,000p -> 1; GROCERY 99p -> 0.

## Outbox events produced (S9; published to Kafka by S11)
Topic `rewards.events.v1`; envelope eventId = Ids.newId(clock), aggregateType "coin_wallet", aggregateId = userId (Kafka key), correlationId = externalTxnId, causationId = incoming card event id, producer "rewards-service"; outbox.payload = full envelope JSON.

## Kafka topics
`card.transactions.v1` (6p), `.retry.5s` (6p), `.retry.1m` (6p), `.dlq` (1p), created by `KafkaTopics.ensureExist` in spend-simulator. `rewards.events.v1` is named in `RewardsEventTypes` but no topic-creation code exists yet (S11). No consumer yet (S10).

## Infra (docker-compose)
postgres:16 host 5433 (rewards_db, booking_db, payment_db); redis 6379; kafka (apache/kafka:3.9.0) localhost:9092 / kafka:19092; kafka-ui http://localhost:8090. Make targets: up, down, reset, logs, ps, build, test, verify, verify-env.

## Tests (Maven's own "Tests run" line is the truth)
Verified before S9: platform-commons 42, rewards-service 71, events-contract 15, spend-simulator 12.
S9 additions, NOT YET RUN (expected totals, verify locally):
- events-contract: +2 (RewardsEventsRoundTripTest) -> 17
- rewards-service: RewardActionTest still 2 tests (one rewritten to ADR-05 numbers); TxnTransitionsTest 32 invocations (24 matrix + 1 coverage + 1 completeness + 1 wire-name + 4 unknown-name + 1 null); CardTransactionEventHandlerTest 16 (Testcontainers Postgres) -> 71 + 48 = 119

## Known issues / TODOs
- S9 code was written without a compiler for the Spring/JDBC classes (only the pure txn classes were compiled and exercised in the sandbox). Expect a possible fix-up loop.
- Rule windows and cap periods use processing time (Clock), not the event's occurred_at; replaying history is judged by today's rules.
- Earn amount comes from the AUTHORIZED event's stored amount; a CLEARED with a different amount is not applied.
- Simulator user ids are random; the S12/S13 demo needs the simulator to emit events for a known registered user (add a --user-ids flag then).
- platform-commons is a dependency of rewards-service only; booking-service/payment-simulator need it (and a JdbcClientConfig) when they start writing repositories.
- Kafka test image (cp-kafka) differs from the compose image (apache/kafka); intentional, documented in kafka-fundamentals.md.
- EventSchemaValidator is not wired into the producer or any consumer.
- Spring Boot 3.5.0 pinned.
