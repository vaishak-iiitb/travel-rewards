# Travel Rewards & Booking Engine: Master Build Plan

> How to build the whole blueprint using **free Claude sessions**, one small verified chunk at a time.
> **Answer up front: 30 core sessions + ~8 fix-up sessions = about 38 sessions.** At 2-4 sessions a day, that is roughly 3-5 weeks. Free-tier limits vary, so treat these as estimates.

---

## 0. Read this first

### 0.1 What I received
The blueprint file you attached ends at **section 5.7**. Sections 6-22 (repo structure, per-service detailed design, API design, testing, load testing, milestones, failure catalog, "what to learn", interview Q&A, glossary) are listed in its table of contents but **are not in the file**. This plan is built from what exists: the 31 ADRs, requirements, invariants, ER/class diagrams and DDL. Where a later section would have supplied detail, the relevant session generates it (e.g. Session 26 produces the repo/API docs, Session 30 the interview Q&A). If you have the rest of the file, paste the relevant section into that session.

### 0.2 Honest caveat on "works perfectly"
Nobody, including me, can guarantee code generated in chat compiles and passes on the first run. What this plan does instead:
- Every session is small enough to fit in one response budget.
- Every session ends with **runnable tests and a verification command**. You do not proceed until it is green.
- Each session produces a `STATE.md` handoff so the next session knows the exact code that exists.
- 8 buffer sessions are reserved for fixing failures (paste the error output, get a patch).

### 0.3 Free-tier constraints that shaped this plan
| Constraint | How the plan handles it |
|---|---|
| Limited output length per reply | Max ~10-14 files per session, files kept small; large files are split |
| Limited context window | Never paste the whole blueprint; each session lists a **context pack** (only the ADRs/sections it needs) |
| Message/usage caps that reset | Sessions are independent; state travels in `STATE.md` |
| Model forgets earlier chats | Each session starts with the **session prompt template** (section 2) |
| Output may be truncated | Ask for "files in batches; say CONTINUE when ready"; the template covers this |

---

## 1. Toolchain you need locally (Session 0, you do this yourself)

Install: JDK 21, Maven 3.9+, Docker Desktop, Git, `make`, k6, Flutter SDK (later), an IDE (IntelliJ Community). Create the Git repo and commit after **every green session** (`git tag session-NN`). If a later session breaks something, you can roll back.

Verification: `java -version`, `mvn -v`, `docker compose version`, `k6 version`.

---

## 2. The session prompt template (copy for every session)

```text
You are a senior Java/Spring backend engineer helping me build the "Travel Rewards & Booking Engine" project in small verified chunks.

## Context pack (pasted below)
<paste ONLY the listed blueprint sections/ADRs for this session>

## Current repo state
<paste docs/STATE.md from the previous session>

## This session: S<NN> - <title>
Goal: <copy "Goal" from the plan>
Deliverables: <copy list from the plan>

## Rules
1. Java 21, Spring Boot 3.x, Maven multi-module, Spring JdbcClient (no JPA), Flyway, Postgres. Never H2. All money in long minor units.
2. First output the FILE TREE of files you will create or change. Then output each file in its own fenced block, headed by its full path.
3. Keep each file complete (no "...rest unchanged"). If output would be too long, stop after a batch and say "CONTINUE?" - I will reply CONTINUE.
4. Write the tests listed in this session (JUnit 5, AssertJ, Testcontainers). Tests must be deterministic (inject java.time.Clock).
5. End with: (a) exact commands to build and run the tests, (b) expected result, (c) an updated docs/STATE.md, (d) the docs/notes files listed for this session.
6. Do not invent classes from earlier sessions; use only what STATE.md lists. If something you need is missing, say so.
7. Add a short "Design choices and trade-offs" section to the notes explaining alternatives rejected.
```

### 2.1 What `docs/STATE.md` must contain (each session updates it)
- Module list and package layout (tree, 2 levels)
- Public classes/interfaces with one-line purpose and method signatures (only the ones later sessions depend on)
- DB tables that exist (name + key columns) and latest Flyway version
- Kafka topics and event types that exist
- Ports, env vars, make targets
- Known issues / TODOs
- Test count and status

Keep it under ~250 lines. If it grows, ask Claude to compress older sections.

### 2.2 Fix-up prompt (use when something fails)
```text
Session S<NN> output fails. Here is the exact command and full error output:
<paste>
Here are the relevant files as they are on disk now:
<paste only the failing files>
Diagnose the root cause first (2-3 sentences), then give a minimal patch as complete replacement files. Do not refactor unrelated code.
```

### 2.3 Definition of Done for every session
- [ ] `mvn -q verify` (or the session's command) is green
- [ ] New tests exist and fail if you break the feature (mutation sanity check: temporarily break the logic, test must fail)
- [ ] Notes `.md` files saved under `docs/`
- [ ] `STATE.md` updated and committed
- [ ] `git tag session-NN`

---

## 3. Phase and session overview

| Phase | Theme | Sessions | Milestone (demoable) |
|---|---|---|---|
| P0 | Foundations | S1-S3 | `make up` starts infra; shared library tested |
| P1 | Rewards core (ledger, wallet, rules) | S4-S7 | Coins earned, reserved, committed, expired in tests |
| P2 | Rewards messaging | S8-S11 | Spend events flow Kafka to coins, idempotent, with DLQ |
| P3 | Auth and Rewards API | S12-S13 | curl login, balance, statement |
| P4 | Payment simulator | S14 | Authorize/capture/void with chaos knobs |
| P5 | Booking core | S15-S18 | Search, holds, no oversell under concurrency |
| P6 | Saga | S19-S23 | Booking succeeds and compensates correctly under failure |
| P7 | Observability, hardening, load | S24-S27 | Dashboards, rate limits, k6 numbers |
| P8 | Flutter client | S28-S31* | App completes a booking end to end |
| P9 | Docs and interview prep | S32-S35* | README, runbook, full interview notes |

\*The numbering above counts finer sessions than the "30 core" headline because P8 and P9 are split up below. **Final count: 35 numbered sessions (S1-S35) + up to 8 fix-up sessions = about 43 at worst, about 38 realistically** (many sessions will pass first time). Order matters; do not skip ahead.

MVP cut line (from blueprint 1.4): everything through **S23 + S26 (load numbers)** is MVP + Core backend. Flutter, tracing, cancellation and CDC are stretch, so if time runs out, cut from the end.

---

## 4. Detailed sessions

Each session lists: **Goal, Context pack, Deliverables (code), Tests, Verify, Notes files, Concepts covered.**

---

### PHASE 0: Foundations

#### S1: Repo skeleton, Maven multi-module, Compose infra
- **Goal:** Empty-but-buildable monorepo and one-command infra.
- **Context pack:** ADR-01, 02, 28, 31; blueprint 3.2-3.4.
- **Deliverables:** parent `pom.xml` (dependencyManagement, Java 21, plugin versions), modules `platform-commons`, `events-contract`, `rewards-service`, `booking-service`, `payment-simulator`, `spend-simulator`; `docker-compose.yml` (Kafka KRaft, kafka-ui, 3 Postgres DBs or 1 instance/3 DBs, Redis); `Makefile` (`up`, `down`, `test`, `build`, `logs`); `.editorconfig`, `.gitignore`; minimal Spring Boot `main` in each service with `/actuator/health`; GitHub Actions workflow running `mvn verify`.
- **Tests:** one context-loads smoke test per service; Testcontainers Postgres smoke test.
- **Verify:** `make up && mvn -q verify`; kafka-ui opens on its port.
- **Notes:** `docs/00-setup.md`, `docs/adr/ADR-01..02.md`, `docs/adr/ADR-28..31.md` (trimmed from the blueprint plus "when the alternative wins").
- **Concepts:** Maven multi-module vs Gradle, BOM/dependencyManagement, Kafka KRaft vs ZooKeeper, Docker networks/healthchecks, why DB-per-service.

#### S2: `platform-commons` part 1: Money, IDs, Clock, errors
- **Goal:** Foundational value types and error model.
- **Context pack:** ADR-05, 30; invariant 6.
- **Deliverables:** `Money` (long minor, currency, exact math with `multiplyExact`), `percentBps` with floor policy, `Ids` (UUIDv7 generator), `TimeConfig` (`Clock` bean), `ApiError` + `ProblemDetail` mapping, `GlobalExceptionHandler`, domain exception hierarchy, `CorrelationIdFilter` (MDC).
- **Tests:** Money property-style tests (overflow throws, rounding floors, currency mismatch rejected), UUIDv7 ordering, filter propagates/generates correlation id.
- **Verify:** `mvn -pl platform-commons test`.
- **Notes:** `docs/notes/money-and-time.md` (float vs BigDecimal vs long, bps math, floor policy, `Clock` injection, UUIDv7 vs v4 vs bigserial).
- **Concepts:** IEEE-754 pitfalls, `BigDecimal.equals` vs `compareTo`, index fragmentation with random UUIDs, RFC 7807 problem details.

#### S3: `platform-commons` part 2: outbox, processed_messages, idempotency store
- **Goal:** The reusable reliability primitives (without Kafka wiring yet).
- **Context pack:** ADR-13, 14, 20; DDL for `outbox`, `processed_messages`, `idempotency_keys`.
- **Deliverables:** Flyway snippets (shared SQL to copy per service), `OutboxRepository` (append in current tx), `ProcessedMessageRepository.tryInsert`, `IdempotencyService` implementing the 6-rule Stripe-style behaviour, request hashing (SHA-256 over canonical JSON).
- **Tests (Testcontainers):** duplicate `tryInsert` returns false; idempotency states (first call, replay, in-progress 409, different-hash 422); outbox row is rolled back with the business tx (prove atomicity by throwing after append).
- **Verify:** `mvn -pl platform-commons verify`.
- **Notes:** `docs/notes/reliability-primitives.md` (dual-write problem, outbox, dedupe-in-same-tx, exactly-once *effect* vs delivery).
- **Concepts:** at-most/at-least/exactly-once, transaction boundaries, `ON CONFLICT DO NOTHING`, idempotency key lifecycle and TTL.

---

### PHASE 1: Rewards core

#### S4: Ledger and accounts
- **Goal:** Append-only double-entry ledger with idempotent posting.
- **Context pack:** ADR-06; DDL ledger tables and triggers; posting-pattern table; invariants 2, 3.
- **Deliverables:** rewards `V001__init.sql` (all tables from 5.5), `LedgerAccountRepository` (get-or-create), `Journal`/`Entry` domain objects with `assertBalanced()`, `LedgerService.post` (idempotent via `UNIQUE(source_type, source_id)`), balance query per account.
- **Tests:** unbalanced journal rejected; duplicate source returns existing journal; UPDATE/DELETE on ledger tables throws (trigger); random-operations property test asserts global sum(debit)=sum(credit) (jqwik optional).
- **Verify:** `mvn -pl rewards-service verify`.
- **Notes:** `docs/notes/double-entry-ledger.md` (debits/credits for a liability, contra accounts, why not a balance column, event sourcing comparison).
- **Concepts:** accounting equation, append-only enforcement via triggers, deferred constraint triggers.

#### S5: Wallet and lots (credit, FEFO)
- **Goal:** Credit coins into lots and read balances.
- **Context pack:** ADR-07, 08; DDL `coin_wallets`, `coin_lots`; invariant 3.
- **Deliverables:** `WalletRepository` (`SELECT ... FOR UPDATE`), `CoinLotRepository`, `WalletService.credit` (ledger post + lot insert + wallet update in one tx), balance/lots read models, expiring-soon query.
- **Tests:** credit creates lot with expiry via `Clock`; wallet == sum(lots) after N credits; concurrent credits to same user stay consistent.
- **Verify:** `mvn -pl rewards-service verify`.
- **Notes:** `docs/notes/wallet-and-lots.md` (FEFO vs FIFO, partial indexes, cached balance vs derived).
- **Concepts:** MVCC, row locks, lock ordering, partial index selection.

#### S6: Reserve / commit / release and clawback
- **Goal:** TCC-style coin reservations used by the saga.
- **Context pack:** ADR-06, 07, 08, 15 (TCC part); `coin_reservations`, `coin_lot_allocations`.
- **Deliverables:** `reserve` (FEFO allocation recorded), `commit` (ledger `REDEEM` post, idempotent), `release` (restore lots), `clawback` (partial when coins already spent, defined policy documented), reservation TTL; all keyed idempotently by `booking_ref`.
- **Tests:** **200 parallel reserves on balance for exactly 50 -> exactly 50 succeed** (CyclicBarrier); commit twice = once; release after commit rejected; release restores exact lots; clawback more than available follows documented policy.
- **Verify:** `mvn -pl rewards-service verify`.
- **Notes:** `docs/notes/reservations-tcc.md`, `docs/notes/concurrency-wallet.md` (pessimistic vs optimistic vs SERIALIZABLE vs advisory locks, deadlock avoidance).
- **Concepts:** Try-Confirm-Cancel, isolation levels, lost update, write skew, `SKIP LOCKED`.

#### S7: Rule engine
- **Goal:** Config-driven earn decisions with caps and explainability.
- **Context pack:** ADR-09; `reward_rules`, `reward_cap_usage`, `earn_decisions` DDL.
- **Deliverables:** `Condition` strategies (`IN`, `EQ`, `GTE`, `LTE`, `BETWEEN`), sealed `RewardAction` (`RateBps`, `FlatCoins`), `RuleEngine.evaluate`, stacking (`EXCLUSIVE`/`ADDITIVE`), priority, effective windows, atomic cap update with partial grant, rule loader + cache, seed rules migration, JSON (de)serialization.
- **Tests:** table-driven unit tests for every operator and stacking mode; cap boundary (exactly at cap, one over, partial); effective window edges via `Clock`; concurrent cap consumption never exceeds max; unknown operator rejected at load.
- **Verify:** `mvn -pl rewards-service verify`.
- **Notes:** `docs/notes/rule-engine.md` (patterns: Strategy, Specification, Chain of Responsibility; Drools/SpEL alternatives and injection risk).
- **Concepts:** sealed types + pattern matching, basis-point math, conditional `UPDATE` as an atomic check-and-set.

---

### PHASE 2: Rewards messaging

#### S8: `events-contract` and spend simulator
- **Goal:** Versioned event envelope and a producer to drive the system.
- **Context pack:** ADR-10, 11, 12.
- **Deliverables:** envelope + payload records for `card.transaction.{authorized,cleared,reversed,refunded}`, JSON Schemas, `docs/event-contracts.md`, schema-validation test util, `spend-simulator` CLI (rate, users, refund %, duplicate %, out-of-order % flags), topic creation script (`card.transactions.v1` 6p, retry tiers, DLQ).
- **Tests:** payload round-trip; schema validation of good/bad samples; unknown fields tolerated; simulator's out-of-order/duplicate modes produce expected sequences (seeded RNG).
- **Verify:** `mvn verify`; run simulator against `make up`, see messages in kafka-ui.
- **Notes:** `docs/notes/kafka-fundamentals.md` (topics, partitions, offsets, consumer groups, rebalancing, `acks`, keys), `docs/notes/event-design.md`.
- **Concepts:** partition-key choice, ordering guarantees, schema evolution, JSON vs Avro/Protobuf.

#### S9: Transaction state machine and earning handler
- **Goal:** Pure domain logic turning events into coins.
- **Context pack:** 5.1 class diagram; ADR-06, 09; FR-R1, R2.
- **Deliverables:** `CardTransaction.apply(event)` state machine with legal-transition table, `TransitionResult` (APPLIED / DUPLICATE / OUT_OF_ORDER / ILLEGAL), `EarnService` (on `CLEARED`: rule engine, journal, lot, `earn_decisions`, outbox `CoinsCredited`), refund handler (clawback + `CoinsClawedBack`).
- **Tests:** full transition matrix; `CLEARED` before `AUTHORIZED` classified out-of-order; duplicate `CLEARED` never double-credits; refund after spend handled per policy.
- **Verify:** `mvn -pl rewards-service verify`.
- **Notes:** `docs/notes/txn-state-machine.md`.
- **Concepts:** state machine design, out-of-order handling, business-key vs message-id idempotency ("belt and braces").

#### S10: Idempotent Kafka consumer, retry topics, DLQ
- **Goal:** Correct consumer under redelivery and failures.
- **Context pack:** ADR-14; `processed_messages`.
- **Deliverables:** listener with manual ack, dedupe+effect in one tx, in-process backoff with jitter, retry topic ladder (5s, 1m) implemented as non-blocking retry, DLQ with headers, replay tool (CLI or endpoint), consumer metrics.
- **Tests (Testcontainers Kafka + Postgres):** same message sent 5 times = one credit; kill-and-restart mid-batch (throw after effect before ack) = no double credit; poison message lands in DLQ and does not block the partition; out-of-order message goes to retry then succeeds; ordering per card preserved.
- **Verify:** `mvn -pl rewards-service verify`, then run simulator with 10% duplicates and check ledger balance.
- **Notes:** `docs/notes/consumer-reliability.md` (rebalance, `max.poll.interval.ms`, commit strategies, poison pills, head-of-line blocking).
- **Concepts:** at-least-once delivery, manual offset commit, consumer lag, rebalance-safe processing.

#### S11: Outbox publisher, jobs (expiry, reservation sweeper, reconciliation)
- **Goal:** Events leave reliably; time-based jobs run safely.
- **Context pack:** ADR-13, 07, 30; FR-R6, R7; invariant 3.
- **Deliverables:** polling outbox publisher (`FOR UPDATE SKIP LOCKED`, sync send, single-instance via `pg_try_advisory_lock`), outbox cleanup, coin expiry job (ledger `EXPIRE` post + lot zeroing), reservation TTL sweeper, nightly reconciliation (wallet vs lots vs ledger) exposing mismatch metric.
- **Tests:** crash after send before commit -> duplicate event but consumer idempotent; expiry with fake `Clock` (advance 12 months); reserved coins not expired; reconciliation detects a manually corrupted wallet; publisher preserves per-aggregate order with one instance.
- **Verify:** `mvn -pl rewards-service verify`.
- **Notes:** `docs/notes/outbox-and-jobs.md` (polling vs CDC/Debezium, ordering caveat, ShedLock/advisory locks, cleanup strategy).
- **Concepts:** dual write, CDC, distributed job locking, idempotent jobs.

---

### PHASE 3: Auth and Rewards API

#### S12: Users, JWT, service-to-service auth
- **Goal:** Secure identity.
- **Context pack:** ADR-21; `users`, `cards`.
- **Deliverables:** register/login/refresh endpoints, Argon2id/bcrypt, RS256 key handling (keys from env/files, not repo), 15-min access + rotating refresh tokens with Redis denylist, Spring Security config, service-JWT for booking->rewards with scope checks, shared JWT validation starter in `platform-commons`.
- **Tests:** login success/failure, expired token, tampered token, wrong scope, refresh rotation reuse detection, user cannot read another user's resources (authorization by owner).
- **Verify:** `mvn -pl rewards-service verify`; curl walkthrough in notes.
- **Notes:** `docs/notes/auth-jwt.md` (JWT anatomy, RS256 vs HS256, revocation, refresh rotation, OWASP ASVS basics, mTLS as production alternative).
- **Concepts:** authN vs authZ, IDOR/BOLA, password hashing, token storage on mobile.

#### S13: Rewards REST API and internal endpoints
- **Goal:** Everything the client and booking service need from rewards.
- **Context pack:** FR-R5, R8, ADR-20, 23 (timeouts), 11 (API section is the one missing from your file; generate it here).
- **Deliverables:** `GET /wallet`, `/wallet/lots`, `/ledger/statement` (cursor pagination), `/transactions`; internal `POST /internal/reservations`, `/{id}/commit`, `/{id}/release` with `Idempotency-Key`; OpenAPI (springdoc); `docs/api/rewards.md`; Postman/Bruno collection.
- **Tests:** MockMvc + Testcontainers API tests; idempotent replay of reserve; pagination stability; 401/403/404/409/422 matrix.
- **Verify:** curl script `scripts/demo-rewards.sh`; expected output in notes.
- **Notes:** `docs/notes/rest-api-design.md` (status codes, idempotent methods, cursor vs offset pagination, versioning, error model).
- **Concepts:** REST maturity, idempotent vs safe methods, pagination trade-offs, N+1.

---

### PHASE 4: Payment simulator

#### S14: Payment simulator with chaos knobs
- **Goal:** Realistic external gateway to break things with.
- **Context pack:** ADR-19, 16; FR-P1, P2.
- **Deliverables:** authorize/capture/void/refund endpoints with idempotency, payment state machine, chaos config (latency, decline %, 5xx %, **succeed-but-drop-response**, duplicate response) changeable at runtime via `/admin/chaos`, seedable RNG for reproducible tests.
- **Tests:** legal/illegal transitions; idempotent replay; `void` on unknown auth returns success; chaos modes behave deterministically with seed.
- **Verify:** `mvn -pl payment-simulator verify`.
- **Notes:** `docs/notes/payments-domain.md` (auth vs capture vs settlement, void vs refund, chargebacks, card network basics, what is simulated vs real; PCI-DSS out of scope).
- **Concepts:** ambiguous timeouts, idempotent retries, webhook duplication.

---

### PHASE 5: Booking core

#### S15: Booking schema, flight seeder, search with cache
- **Goal:** Searchable inventory.
- **Context pack:** ADR-17, 26, 29; 5.4 ER, 5.6 DDL; FR-B1.
- **Deliverables:** booking `V001__init.sql`, schedule-to-instance seeder (90 days), fare buckets, search endpoint (filters, sorting, pagination), Redis cache-aside with TTL jitter, `docs/api/booking-search.md`.
- **Tests:** seeder idempotent (run twice = same rows); search correctness for cabin/date/pax; cache hit/miss; stampede guard unit test; explain-plan check that the search index is used (`EXPLAIN` assertion in a test or documented).
- **Verify:** `mvn -pl booking-service verify`; curl search.
- **Notes:** `docs/notes/search-and-caching.md` (cache-aside vs write-through, invalidation, stampede, stale-read stance "search is eventually consistent, booking is strongly consistent").
- **Concepts:** composite index column order, covering indexes, cache pitfalls, `EXPLAIN ANALYZE`.

#### S16: Inventory and holds
- **Goal:** Race-free seat holding.
- **Context pack:** ADR-17, 18; invariant 1.
- **Deliverables:** `FareBucketRepository.tryReserve` (conditional `UPDATE ... RETURNING`), `HoldService` (create, confirm with `WHERE status='ACTIVE'`, release, extend up to hard cap), `UNIQUE(booking_id)` behaviour on retry.
- **Tests:** **500 concurrent holds on a bucket with 30 seats -> exactly 30 succeed, `seats_available = 0`, never negative**; invariant query (`available + active holds + confirmed = total`) after chaos; retry of hold for same booking is a no-op; confirm on swept hold returns 0 rows.
- **Verify:** `mvn -pl booking-service verify`.
- **Notes:** `docs/notes/inventory-concurrency.md` (READ COMMITTED + EvalPlanQual explanation, `CHECK` as last defense, seat rows vs counters, RBD/fare classes).
- **Concepts:** row-level locking, re-evaluation after lock wait, oversell prevention, optimistic vs pessimistic.

#### S17: Hold sweeper and expiry races
- **Goal:** Holds expire safely.
- **Context pack:** ADR-18 (race section), 30.
- **Deliverables:** sweeper with `SKIP LOCKED LIMIT 100` and counter restoration in one tx, sweep metrics, schedule config.
- **Tests:** fake-clock expiry restores seats; two sweepers concurrently never double-restore; **expiry-vs-confirm race** (run 1000 iterations with barrier: outcome is always exactly one of confirmed or expired, invariant holds).
- **Verify:** `mvn -pl booking-service verify`.
- **Notes:** `docs/notes/hold-expiry.md` (Redis TTL vs DB expiry, lossy keyspace notifications, why never hold locks during payment).
- **Concepts:** `SKIP LOCKED` work queues, time in tests, distributed job coordination.

#### S18: Create-booking API with idempotency
- **Goal:** Accept a booking request and persist saga seed atomically.
- **Context pack:** FR-B2, B5, B6; ADR-20, 15.
- **Deliverables:** `POST /bookings` (validate passengers, split coins/cash with the `total = cash + coins*100` rule, idempotency filter), booking + passengers + `saga_instances` row in one tx, `GET /bookings/{id}` with step timeline, `GET /bookings` history, `docs/api/booking.md`.
- **Tests:** same key twice returns same booking; same key different payload -> 422; concurrent same-key requests -> one booking; coins > balance rejected early with clear error; owner-only access.
- **Verify:** `mvn -pl booking-service verify`; curl demo.
- **Notes:** `docs/notes/api-idempotency.md`.
- **Concepts:** accepted-then-async (202) pattern, idempotency-key scoping, request hashing.

---

### PHASE 6: Saga

#### S19: Saga state machine and persistence
- **Goal:** DB-driven orchestrator skeleton with no remote calls yet (fake steps).
- **Context pack:** ADR-15, 16; `saga_instances`, `saga_step_log`; 5.2 class diagram.
- **Deliverables:** `SagaState` enum + legal transitions (forward and compensating), `SagaStep` interface (`execute`, `compensate`, `kind`), `SagaOrchestrator.advance` (one step per tx, optimistic `version` check), step log writer, `next_retry_at` backoff policy, pivot semantics.
- **Tests:** table-driven transition tests; failure before pivot triggers reverse-order compensation; failure after pivot never compensates, only retries; concurrent advance of same saga - only one wins (version check); step log append-only.
- **Verify:** `mvn -pl booking-service verify`.
- **Notes:** `docs/notes/saga-theory.md` (orchestration vs choreography vs 2PC vs TCC, pivot/retriable/compensable taxonomy, semantic locks, isolation anomalies in sagas).
- **Concepts:** ACD without I, countermeasures for lack of isolation, saga vs distributed transaction.

#### S20: Remote clients with resilience
- **Goal:** Ports and adapters to rewards and payment.
- **Context pack:** ADR-16, 23; API docs from S13/S14.
- **Deliverables:** `RewardsClient`, `PaymentClient` ports + REST adapters (`RestClient`, timeouts 500ms/2s), Resilience4j retry (backoff+jitter), circuit breaker, bulkhead, idempotency key derivation (`{sagaId}:{step}:{attempt-independent}`), error classification (retryable / terminal / ambiguous).
- **Tests (WireMock):** timeout then success with same key; 5xx retry then circuit opens; 4xx terminal not retried; slow payment does not starve rewards (bulkhead); idempotency key identical across retries.
- **Verify:** `mvn -pl booking-service verify`.
- **Notes:** `docs/notes/resilience.md` (timeouts, retries, jitter, breaker states, bulkheads, backpressure, retry amplification).
- **Concepts:** hexagonal architecture, thundering herd, cascading failure, metastable failure.

#### S21: Real saga steps S1-S5 (create through issue ticket)
- **Goal:** Forward path up to and including the pivot.
- **Context pack:** ADR-15 step table, 18, 19; steps code from S19-S20.
- **Deliverables:** `HoldInventoryStep`, `ReserveCoinsStep` (skip if 0), `AuthorizePaymentStep` (skip if 0 cash), `IssueTicketStep` (hold `ACTIVE->CONFIRMED` first, PNR generator Crockford base32 with collision retry, tickets idempotent), compensations for each.
- **Tests:** happy path to ticket; payment declined -> coins released, hold released, booking `FAILED`; coin reservation fails -> hold released; hold swept before pivot -> void + release; PNR uniqueness under concurrency.
- **Verify:** `mvn -pl booking-service verify` with WireMock or the real simulator via Testcontainers.
- **Notes:** `docs/notes/saga-steps.md`.
- **Concepts:** pivot transaction, compensation semantics, PNR/ticket domain.

#### S22: Post-pivot steps, recovery job, events
- **Goal:** Finish forward path and make everything crash-resumable.
- **Context pack:** ADR-13, 15; step table S6-S8.
- **Deliverables:** `CommitCoinsStep`, `CapturePaymentStep`, `MarkConfirmed` (+ outbox `BookingConfirmed`/`BookingFailed`), recovery scheduler (`SELECT ... WHERE next_retry_at <= now() FOR UPDATE SKIP LOCKED`), stuck-saga alert metric, booking outbox publisher reuse.
- **Tests:** kill orchestrator mid-saga (simulate by stopping after each step in a loop) -> recovery completes; post-pivot failures retried until success; `CONFIRMED` only when coins committed and payment captured; events emitted exactly once logically.
- **Verify:** `mvn -pl booking-service verify`.
- **Notes:** `docs/notes/saga-recovery.md`.
- **Concepts:** crash-consistency testing, retriable transactions, at-least-once + idempotent consumers on events.

#### S23: End-to-end failure-injection suite
- **Goal:** Prove the invariants across all three services.
- **Context pack:** 2.3 invariants, FR-P2, 18 (failure catalog is missing from your file; generate it here).
- **Deliverables:** `e2e-tests` module (Testcontainers/Compose), scenarios: happy, decline, timeout-after-success (ambiguous capture), duplicate response, rewards down, Kafka down, crash of each service at each step, concurrent bookings for last seats with coins contention; **invariant checker** that queries all DBs after each scenario (inventory, ledger balance, wallet, no orphan holds/reservations/authorizations); `docs/failure-modes.md` (catalog with detection + mitigation).
- **Tests:** the scenarios above are the tests; each ends with `assertAllInvariants()`.
- **Verify:** `make e2e`; keep the report as a demo artifact.
- **Notes:** `docs/notes/failure-modes.md`, `docs/demo-script.md`.
- **Concepts:** chaos testing, Toxiproxy, invariant-based testing, fault models.

---

### PHASE 7: Observability, hardening, load

#### S24: Metrics, logging, dashboards
- **Context pack:** ADR-24, 30.
- **Deliverables:** Micrometer metrics (RED, saga step timers/outcome counters, outbox lag, consumer lag, sweep counts, DLQ, lock wait), JSON logs with MDC (correlation/saga/booking/user), Prometheus config, Grafana provisioned dashboards (per service + "Business & Saga"), optional OpenTelemetry agent config with `traceparent` propagation through HTTP and Kafka headers.
- **Tests:** metrics endpoint exposes expected names after a scenario; log line contains correlation id; PII-not-logged assertion test.
- **Verify:** `make up`, run demo, open Grafana.
- **Notes:** `docs/notes/observability.md` (RED/USE, histograms vs summaries, cardinality, SLO/SLI, tracing basics).

#### S25: Rate limiting, security hardening, architecture tests
- **Context pack:** ADR-22, 21, 25.
- **Deliverables:** Redis token bucket (Lua or Bucket4j), fail-open/closed policy documented, security headers, input validation (Bean Validation), secrets via env, dependency scan in CI (OWASP dependency-check), ArchUnit rules (domain must not import Spring/JDBC, no cross-service DB access), Nginx edge config.
- **Tests:** burst is limited with `429 + Retry-After`; limiter per-user isolation; ArchUnit suite; Redis down behaviour matches policy.
- **Notes:** `docs/notes/security-and-rate-limiting.md` (token bucket vs leaky vs fixed/sliding window, OWASP API Top 10).

#### S26: Load testing and benchmarks
- **Context pack:** NFR table 2.2 (blueprint section 16 missing; generate here).
- **Deliverables:** k6 scripts (search, create-booking, spend-event producer), scenarios (ramp, spike, soak-short), threshold checks, `docs/benchmarks.md` template with machine specs, Postgres tuning notes (pool sizing with HikariCP, virtual threads toggle), before/after experiment (e.g. with vs without cache).
- **Tests:** scripts run in smoke mode in CI.
- **Verify:** run locally, **record real numbers**; never write numbers you did not measure.
- **Notes:** `docs/notes/performance.md` (Little's Law, connection pool sizing, virtual threads caveats, p95 vs average, coordinated omission).

#### S27: Stretch pack (choose any; each is optional)
Cancellation/refund saga; velocity/fraud rules with Redis sliding window; Debezium CDC variant; async command/reply saga transport. Each is a mini-session with the same structure. Skip if short on time.

---

### PHASE 8: Flutter client (stretch relative to backend, but strong signal)

#### S28: App scaffold, auth, API layer
- **Deliverables:** Flutter project, Riverpod, go_router, Dio interceptors (auth refresh, idempotency-key injection, retry), freezed models, secure token storage, login screen, theming (Material 3, light/dark), error handling.
- **Tests:** unit tests for interceptors and repositories, widget test for login.
- **Notes:** `docs/notes/flutter-architecture.md` (Riverpod vs Bloc vs Provider, immutability, unidirectional data flow).

#### S29: Rewards screens
- **Deliverables:** transaction feed, balance and expiring-lots card, statement with pagination, pull-to-refresh, skeleton loaders, empty/error states.
- **Tests:** widget tests with mocked providers; golden tests for key widgets.

#### S30: Search and booking flow
- **Deliverables:** search form, results, passenger form with validation, coin slider (coins vs cash split), review screen, submit with idempotency key.
- **Tests:** flow widget test; validation tests.

#### S31: Live booking status, history, polish
- **Deliverables:** status screen polling with backoff, timeline of saga steps, history, offline/error banners, app icon/splash, README screenshots.
- **Tests:** polling logic unit tests; integration test against `make up` (optional).

---

### PHASE 9: Documentation and interview prep

#### S32: README, architecture docs, runbook
- **Deliverables:** polished `README.md` (pitch, diagrams, quick start, results, non-goals, honest limitations), `docs/architecture.md` (all Mermaid diagrams), `docs/adr/` complete, `docs/runbook.md` (stuck saga, DLQ replay, outbox lag, reconciliation mismatch, how to diagnose), repo structure doc and API index (blueprint sections 6, 11 equivalents).
- **Verify:** a fresh clone + `make up` + demo script works (test on a clean machine or new folder).

#### S33-S35: Interview notes volumes (see section 6)
- **S33:** Java/Spring/DB fundamentals notes
- **S34:** Distributed systems, Kafka, messaging notes
- **S35:** Project defense Q&A, system-design walkthroughs, behavioural stories, resume bullets

---

## 5. Concept coverage map (nothing missed)

Every topic mentioned in the blueprint and the session where it is built and explained:

| Topic | Session | Topic | Session |
|---|---|---|---|
| Money as integer, bps math | S2 | Outbox pattern | S3, S11 |
| UUIDv7, Clock injection | S2 | Idempotency keys (API) | S3, S13, S18 |
| Double-entry ledger | S4 | Consumer dedupe | S3, S10 |
| FEFO lots, expiry | S5, S11 | Retry topics, DLQ | S10 |
| Row locking, isolation levels | S5, S6 | Kafka partitions/ordering | S8 |
| TCC reserve/commit/release | S6 | Event schema evolution | S8 |
| Rule engine, caps | S7 | JWT, refresh rotation | S12 |
| Txn state machine | S9 | Payment auth/capture | S14 |
| Reconciliation | S11 | Search caching | S15 |
| Fare buckets, oversell prevention | S16 | Hold expiry, `SKIP LOCKED` | S16, S17 |
| Saga orchestration, pivot | S19-S22 | Circuit breaker, bulkhead | S20 |
| Failure injection | S23 | Metrics/tracing/logging | S24 |
| Rate limiting | S25 | Load testing | S26 |
| Flutter state management | S28-S31 | ArchUnit, Testcontainers | S1, S25 |
| Virtual threads | S26 | Flyway, migrations | S1, S4, S15 |

---

## 6. Interview notes plan (detailed, per topic)

You asked for notes on every topic that might come up. Each build session already produces a `docs/notes/*.md` file for its own topics. Sessions S33-S35 add the cross-cutting volumes. Below is the **checklist of what every note must contain** and the list of topics. Ask Claude to write each topic in this format:

```text
For topic <X>: (1) one-paragraph plain-English explanation, (2) how it works internally, (3) how MY project uses it (file names), (4) alternatives and when each wins, (5) failure modes and pitfalls, (6) 5 likely interview questions with model answers, (7) one code snippet or diagram, (8) 3 follow-up "gotcha" questions.
```

### 6.1 S33 - Java, Spring, database fundamentals
- **Java 21:** records, sealed interfaces, pattern matching for switch, `Optional`, streams pitfalls, `equals/hashCode`, immutability, generics/type erasure, `CompletableFuture`, `ExecutorService`, `synchronized` vs `ReentrantLock`, `volatile`, Java Memory Model/happens-before, `ConcurrentHashMap` internals, `HashMap` internals, GC basics (G1, generational), virtual threads (pinning), `java.time`.
- **Spring Boot:** IoC/DI, bean lifecycle and scopes, auto-configuration, `@Transactional` (proxy, propagation, isolation, self-invocation trap, rollback rules), AOP, filters vs interceptors, Spring Security filter chain, `@Scheduled`, profiles, actuator, `RestClient`, validation.
- **JPA (conceptual, since we chose JDBC):** entities, lazy vs eager, N+1, first-level cache, dirty checking, `@Version`, `merge` vs `persist`, when JPA wins over JDBC.
- **SQL/Postgres:** ACID, isolation levels and anomalies (dirty, non-repeatable, phantom, write skew), MVCC, row locks (`FOR UPDATE`, `SKIP LOCKED`, `NOWAIT`), deadlocks, B-tree indexes, composite index order, partial and covering indexes, `EXPLAIN ANALYZE`, vacuum/bloat, `ON CONFLICT`, `RETURNING`, CTEs, window functions, pagination (keyset vs offset), connection pooling (HikariCP sizing), `CREATE INDEX CONCURRENTLY`, migrations strategy.
- **Data structures/algorithms likely tied to the project:** token bucket, sliding window, LRU cache, priority queues (expiry), binary search on sorted lots, interval merging (effective dates), Crockford base32 encoding.
- **Testing:** test pyramid, mocks vs fakes, Testcontainers, flaky test causes, property-based testing, contract tests.

### 6.2 S34 - Distributed systems and messaging
- **Kafka:** log structure, partitions, replication/ISR, leader election (KRaft), `acks`, `min.insync.replicas`, idempotent producer, transactions (what they do and do not cover), consumer groups/rebalancing, offset commit strategies, retention vs compaction, lag, ordering, exactly-once semantics myths, Kafka vs RabbitMQ vs SQS.
- **Distributed theory:** CAP and PACELC, consistency models (strong, eventual, causal, read-your-writes), two generals problem, idempotency, at-least-once + dedupe = effectively-once, clocks (wall vs logical, NTP skew), leader election, consensus overview (Raft), quorum.
- **Patterns:** saga (orchestrated/choreographed), TCC, 2PC/3PC and why not, outbox/inbox, CDC, event sourcing, CQRS, strangler, circuit breaker, bulkhead, retry with jitter, timeout budgets, backpressure, load shedding, rate limiting algorithms, cache patterns, sharding/partitioning, consistent hashing.
- **API design:** REST vs gRPC vs GraphQL, idempotency, pagination, versioning, backward compatibility, error contracts, webhooks.
- **Security:** OAuth2/OIDC flows overview, JWT pitfalls (`alg=none`, key confusion), OWASP top 10, secrets management, CORS/CSRF, mTLS, PII handling.
- **Payments/fintech domain:** authorization/clearing/settlement lifecycle, MCC codes, interchange (overview), reconciliation, ledgers, chargebacks, refunds vs reversals, rewards liability accounting and breakage, expiry regulation considerations (high level), why PCI-DSS matters (and that you did not implement it).
- **Travel domain:** GDS vs NDC, fare classes/RBD, PNR, ticketing, hold/TTL, overbooking, schedule vs instance, fare rules (overview).

### 6.3 S35 - Project defense and system design
- **Project defense (per ADR-01 to 31):** for each ADR, argue chosen, argue the opposite, state when the alternative wins. Include "what breaks first at 100x load" and "what I would change in production".
- **Invariant walkthroughs:** how each of the 6 invariants is enforced, where (DB constraint, code, job), and how you tested it.
- **Failure walkthroughs (draw each on a whiteboard):** timeout-after-success payment; hold expires during payment; consumer crash after DB commit before ack; outbox publisher crash; duplicate booking request; wallet double-spend attempt.
- **System design rehearsals** (30 questions): design a rewards platform, a flight booking system, a payment gateway, a rate limiter, a notification system, an idempotent API, a job scheduler, a ledger, a seat-reservation system, a URL shortener (warm-up). For each: requirements, estimation, API, data model, scaling, failures.
- **Behavioural:** 6 STAR stories from this project (hardest bug, trade-off decision, testing for correctness, ambiguity, learning something new, cutting scope).
- **Resume and honesty:** 4-5 metric-backed bullets using only measured numbers; a "what is simulated" statement; 60-second and 3-minute project pitches.

### 6.4 Quick cheat sheet (memorize these one-liners)
- **Why saga, not 2PC?** Participants are REST/Kafka systems that cannot join a 2PC, and 2PC blocks on coordinator failure. Saga trades isolation for availability and needs compensations.
- **How do you avoid double-spend?** Per-user wallet row lock, reservation keyed by booking_ref (unique), ledger source unique constraint, tests with 200 parallel requests.
- **How do you avoid oversell?** Conditional `UPDATE ... WHERE seats_available >= n` (atomic under row lock and re-check), `CHECK >= 0`, hold rows with unique booking id, sweeper in the same tx as counter restore.
- **What if the payment call times out?** Outcome is unknown; retry with the same idempotency key; compensate with `void` (idempotent) only after retries are exhausted.
- **Why outbox?** DB and Kafka cannot be made atomic; writing the event in the same DB tx makes publication at-least-once and consumers idempotent.
- **Exactly-once?** Not delivery; exactly-once *effect* via idempotent consumers and dedupe in the same tx.
- **Why no JPA?** Correctness depends on explicit SQL (locks, `ON CONFLICT`, `SKIP LOCKED`); I still know JPA and when I would choose it.
- **Why not H2?** It hides Postgres locking/isolation behaviour, which is the point.
- **What would you do at 100x?** Partition tables, more Kafka partitions (mind key remapping), read replicas for search, CDC instead of polling, per-shard wallets, async saga transport.

---

## 7. Session timeline estimate

| Week | Sessions | Notes |
|---|---|---|
| 1 | S1-S7 | Foundations and rewards core; heavy on tests, expect 2-3 fix-ups |
| 2 | S8-S14 | Kafka is where most fix-ups happen (config, Testcontainers) |
| 3 | S15-S22 | Booking and saga; the most conceptually dense week |
| 4 | S23-S27 | Failure injection, observability, load numbers |
| 5 | S28-S31 | Flutter |
| 6 | S32-S35 | Docs, README, interview notes, rehearsal |

If you have less time: do S1-S23, S26, S32, S35 (about 27 sessions). That is a complete, defensible backend project.

---

## 8. Quality gates (do not skip)

1. **Green build before moving on**, always.
2. **Break-it check:** after each concurrency or idempotency test passes, comment out the safeguard once and confirm the test fails. A test that cannot fail proves nothing.
3. **Read the code:** if you cannot explain a class, do not commit it. Ask Claude to explain it and add that to the notes.
4. **No invented metrics.** Only numbers from your own k6 runs, with machine specs.
5. **Commit and tag each session.** Small diffs make fix-ups easy.
6. **Keep `STATE.md` accurate**; a stale state file is the number one cause of broken later sessions.

## 9. Suggested repo layout (target)

```text
travel-rewards/
  pom.xml  Makefile  docker-compose.yml  README.md
  platform-commons/  events-contract/
  rewards-service/   booking-service/   payment-simulator/   spend-simulator/
  e2e-tests/         load-tests/  (k6)  ops/ (prometheus, grafana, nginx)
  mobile/ (flutter)
  docs/
    STATE.md  architecture.md  event-contracts.md  failure-modes.md  runbook.md  benchmarks.md
    adr/      notes/      api/
```

## 10. Next step
Start with **S1**. Paste the session template from section 2, plus ADR-01, 02, 28, 31 and blueprint sections 3.2-3.4. When S1 is green, come back with `STATE.md` and continue.
