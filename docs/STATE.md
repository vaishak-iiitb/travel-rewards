# STATE.md (after S8)

## Modules
- platform-commons   Spring-context/web/jdbc library                              package com.travelrewards.commons
- events-contract    Event envelope + schema validation (S8, no longer empty)     package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db (ledger, wallet, reservations, rule engine) package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db                             package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db                             package com.travelrewards.payment
- spend-simulator    Real CLI now (S8): generates + publishes card-txn events     package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16, **Apache Kafka (KRaft, apache/kafka:3.9.0) now actively used**. Testcontainers only (never H2, never a Kafka mock).

## events-contract package layout (S8, new)
```
com.travelrewards.events
  EventEnvelope<T>          record(eventId, eventType, eventVersion, occurredAt, aggregateType, aggregateId,
                                     correlationId, causationId, producer, payload); eventVersion >= 1 enforced
  EventJsonMapper            shared ObjectMapper: snake_case, NON_NULL on write, unknown fields tolerated on read, JavaTimeModule registered
  cardtxn/
    CardTransactionPayload    record(externalTxnId, cardId, userId, merchantName, mcc, category, amountPaise, currency) - same shape for all 4 event types
    CardTransactionEventTypes  String constants: AUTHORIZED/CLEARED/REVERSED/REFUNDED
  validation/
    EventSchemaValidator        validateEnvelope(json), validateCardTransactionPayload(json) - hand-rolled, see event-design.md for why
    SchemaValidationException    carries every violation found, not just the first
  (resources) schemas/envelope.schema.json, schemas/card-transaction-payload.schema.json — draft-07 docs, not mechanically enforced
```

## spend-simulator package layout (S8, was a placeholder, now real)
```
com.travelrewards.spend
  SimulatorConfig              record; parse(String[] args) — hand-rolled --key=value flags (bootstrap-servers, users, count, refund-pct, duplicate-pct, out-of-order-pct, seed)
  GeneratedEvent                record(eventId, eventType, cardId, payload) — pure output, no envelope/Kafka yet
  SpendEventSequenceGenerator    pure + deterministic given config.seed(); generate() -> List<GeneratedEvent>
  KafkaTopics                   CARD_TRANSACTIONS (6p), _RETRY_5S (6p), _RETRY_1M (6p), _DLQ (1p); ensureExist(bootstrapServers) — idempotent
  KafkaEventPublisher            wraps GeneratedEvent in EventEnvelope, publishes keyed by card_id, acks=all + idempotent producer
  SpendSimulatorMain              CLI entry point: ensure topics -> generate -> publish -> print summary
```

## Public classes/interfaces (that later sessions may depend on)
- Everything from S2-S7 unchanged.
- `EventEnvelope<T>` / `EventJsonMapper` / `CardTransactionPayload` / `CardTransactionEventTypes` — **S9 (transaction state machine) and S10 (Kafka consumer) are the next real callers**, on the rewards-service side (consuming, not producing).
- `EventSchemaValidator` — S10's consumer can optionally validate inbound messages before processing; not yet wired as a consumer-side guard (no consumer exists yet).
- `KafkaTopics.CARD_TRANSACTIONS` etc. — **S10's consumer subscribes to this exact topic name.**

## DB
No new migrations this session (S8 touches no database — events-contract and spend-simulator are both DB-free by design).

## Infra (docker-compose)
- postgres:16 host port 5433, DBs: rewards_db, booking_db, payment_db
- redis 6379
- kafka (KRaft, apache/kafka:3.9.0) host localhost:9092, in-network kafka:19092 — **now has real traffic once spend-simulator runs**
- kafka-ui http://localhost:8090 — **where to actually watch the messages**

## Kafka topics (S8, new)
`card.transactions.v1` (6p), `card.transactions.retry.5s` (6p), `card.transactions.retry.1m` (6p), `card.transactions.dlq` (1p) — all created idempotently by `KafkaTopics.ensureExist`, called at spend-simulator startup. No consumer exists yet (S10).

## Make targets
up, down, reset, logs, ps, build, test, verify, verify-env

## Test count and status
- 3 services x 2 smoke tests = 6 (green as of S1)
- platform-commons: 42 tests (green as of S3)
- rewards-service: 71 tests (green as of S7, confirmed via Maven's own "Tests run: 71" line — see note in prior STATE.md history about not trusting my own arithmetic over Maven's output)
- events-contract S8 additions (not yet run — verify locally):
  - EventEnvelopeRoundTripTest: 5 tests (pure, no DB/Kafka)
  - EventSchemaValidatorTest: 10 tests (pure, no DB/Kafka)
- spend-simulator S8 additions (not yet run — verify locally):
  - SpendEventSequenceGeneratorTest: 8 tests (pure, no Kafka — seeded RNG structural properties)
  - KafkaPublishingIntegrationTest: 4 tests (Testcontainers Kafka — topic creation, idempotent setup, schema-valid+readable messages, partition-key correctness)
  - **This is the first Testcontainers *Kafka* (not Postgres) test in the project** — expect container pull/startup time on first run.
- S8 total: 27 new tests across 2 modules. **Trust `mvn test`'s own "Tests run: N" line over any number in this file or in chat.**

## Known issues / TODOs
- No consumer exists yet for `card.transactions.v1` — S10 is the first session that reads from it. Until then, running the simulator against `make up` fills the topic but nothing processes the messages (fine — kafka-ui lets you inspect them regardless).
- `EventSchemaValidator` is not wired into `KafkaEventPublisher` — the publisher trusts its own serialization is correct rather than self-validating before sending. Worth adding as a safety net if/when the simulator grows more producer logic paths.
- events-contract intentionally has zero Kafka dependency (pure DTOs + validation); spend-simulator owns kafka-clients. Any future producer (e.g. booking-service's outbox publisher in S11) should depend on events-contract the same way, adding its own Kafka client dependency rather than events-contract gaining one.
- platform-commons is still a dependency of rewards-service only; booking-service and payment-simulator still don't depend on it.
- Spring Boot patch version 3.5.0 pinned; bump later if desired.
