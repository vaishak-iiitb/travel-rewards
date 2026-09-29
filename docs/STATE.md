# STATE.md (after S3)

## Modules
- platform-commons   Spring-context/web/jdbc library (S2 + S3)          package com.travelrewards.commons
- events-contract    (empty jar; S8 fills it)                          package com.travelrewards.events
- rewards-service    Spring Boot :8081, DB rewards_db                  package com.travelrewards.rewards
- booking-service    Spring Boot :8082, DB booking_db                  package com.travelrewards.booking
- payment-simulator  Spring Boot :8083, DB payment_db                  package com.travelrewards.payment
- spend-simulator    plain Java CLI placeholder                        package com.travelrewards.spend

## Stack
Java 21, Spring Boot 3.5.0 (parent POM = BOM), Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres 16. Testcontainers only (never H2).

## platform-commons package layout
```
com.travelrewards.commons
  money/        Money (record: long minor + currency), CurrencyMismatchException
  id/           Ids (UUIDv7 generator, takes java.time.Clock)
  time/         TimeConfig (@Configuration, publishes Clock.systemUTC() bean)
  error/        DomainException (abstract base, carries errorCode)
                NotFoundException, ConflictException, ValidationException, InsufficientBalanceException
                GlobalExceptionHandler (@RestControllerAdvice -> RFC 7807 ProblemDetail)
  web/          CorrelationIdFilter (OncePerRequestFilter; header X-Correlation-Id; MDC key correlationId)
  outbox/       OutboxRecord, OutboxRepository (append-only; no publisher yet, that's S11)
                ProcessedMessageRepository (consumer dedupe: tryInsert(consumer, messageId))
  idempotency/  IdempotencyOutcome (sealed: Proceed/Replay/InProgress/PayloadMismatch)
                IdempotencyService (begin/complete, ADR-20's 6-rule behaviour)
                RequestHasher (canonical-JSON SHA-256)
```

## Public classes/interfaces (that later sessions may depend on)
- `Money(long minor, String currency)` record: `.plus`, `.minus`, `.percentBps(int bps)` (floors), `.isPositive`, `.isNegative`, static `Money.of(minor, currency)`, `Money.zero(currency)`. Throws `CurrencyMismatchException` on cross-currency ops, `ArithmeticException` on overflow.
- `Ids.newId()` / `Ids.newId(Clock)` -> UUIDv7 `java.util.UUID`.
- `TimeConfig` bean `Clock clock()` -> inject `Clock` anywhere "now" is needed; never call `Instant.now()` directly in domain code.
- `DomainException.errorCode()` -> stable machine-readable code separate from the message.
- `GlobalExceptionHandler`, `CorrelationIdFilter` -- **still not component-scanned by any service; see Known issues.**
- `OutboxRepository(JdbcClient).append(OutboxRecord)` -- insert-only, in the caller's current transaction. `.existsByEventId(UUID)`, `.countUnpublished()` for tests/ops. No publish/poll logic yet (S11).
- `ProcessedMessageRepository(JdbcClient).tryInsert(String consumer, UUID messageId) -> boolean` -- false means duplicate, caller must skip the business effect.
- `IdempotencyService(JdbcClient).begin(String scope, String idemKey, String requestHash) -> IdempotencyOutcome` and `.complete(scope, idemKey, responseStatus, responseBodyJson)`. Switch on the sealed `IdempotencyOutcome` (Proceed/Replay/InProgress/PayloadMismatch).
- `RequestHasher.sha256(Object payload) -> String` (64-char hex, canonical JSON key order).

## DB
Flyway migrations that exist, per service:
- rewards-service, booking-service, payment-simulator each have `V001__reliability_primitives.sql`, creating `outbox`, `processed_messages`, `idempotency_keys` (identical copies, per ADR-28 "duplicate shared infra SQL, not domain SQL").

**IMPORTANT for S4 (rewards ledger) and S15 (booking schema):** the blueprint's
`V001__init.sql` listings in section 5.5/5.6 also define these same three
tables under a "Cross-cutting tables" heading. Since V001 is now taken by
`V001__reliability_primitives.sql` in each service, the next migration in
each service MUST (a) use `V002` or later, and (b) have those three
`CREATE TABLE` statements removed from the copied DDL to avoid
"relation already exists" errors.

## Infra (docker-compose)
- postgres:16 host port 5433 (user/pass postgres/postgres), DBs: rewards_db, booking_db, payment_db
- redis 6379
- kafka (KRaft, apache/kafka:3.9.0) host localhost:9092, in-network kafka:19092
- kafka-ui http://localhost:8090

## Kafka topics
None yet (S8).

## Make targets
up, down, reset, logs, ps, build, test, verify, verify-env

## Test count and status
- 3 services x 2 smoke tests = 6 (green as of S1)
- platform-commons: 23 tests green as of S2 (Money 15, Ids 4, CorrelationIdFilter 4)
- platform-commons S3 additions (not yet run against real `mvn verify` — verify locally):
  - OutboxRepositoryTest: 5 tests (incl. the rollback-atomicity test)
  - ProcessedMessageRepositoryTest: 3 tests
  - RequestHasherTest: 4 tests
  - IdempotencyServiceTest: 7 tests (incl. a 20-thread concurrency race test)
  - S3 total: 19 new tests; platform-commons running total: 42

## Known issues / TODOs
- platform-commons is still not a `<dependency>` of rewards-service/booking-service/payment-simulator's pom.xml yet. Add it when a service first needs Money/Ids/error model/outbox/idempotency (likely S4 for rewards-service).
- GlobalExceptionHandler and CorrelationIdFilter rely on component scanning; once platform-commons is a dependency, each service's `@SpringBootApplication` will need `scanBasePackages = {"com.travelrewards.<service>", "com.travelrewards.commons"}` (or an explicit `@Import`) to pick them up.
- Each service now needs a real `JdbcClient` bean to actually construct `OutboxRepository`/`ProcessedMessageRepository`/`IdempotencyService` — a small `@Configuration` (e.g. `JdbcClientConfig`) providing `JdbcClient.create(DataSource)` per service, likely added alongside S4's rewards ledger work.
- Spring Boot patch version 3.5.0 pinned; bump later if desired.
