# S35: Project defense

How to defend each decision, how the invariants are enforced, and how the system behaves under the six classic failures. Everything external is simulated: the card network and gateway, the airline inventory, and the coins. Numbers come only from `docs/benchmarks.md`, which were measured on one 8 GiB M1 laptop that ran the services and all the infrastructure.

---

## 1. The ADRs, argued both ways

For each decision: what was chosen, the strongest case against it, and when the alternative wins. Full text: `docs/adr/ADR-NN.md`.

| ADR | Chosen | Strongest case against | The alternative wins when |
|---|---|---|---|
| 01 Topology | 2 real services (rewards, booking), a payment simulator, a spend simulator | "Microservices for a solo project is overkill; a modular monolith gives the same lessons" | One team ships one deployable. Here the point is cross-DB consistency, which a monolith would hide in one transaction |
| 02 Java 21 + Boot 3 | Records, sealed types, pattern switch, mature Spring | Kotlin is terser; Go has a smaller runtime | The team already writes Kotlin, or you need tiny containers and fast cold starts |
| 03 JdbcClient + Flyway | Explicit SQL for locks, `ON CONFLICT`, `SKIP LOCKED` | JPA gives less boilerplate, dirty checking, `@Version` | CRUD-heavy domains with object graphs, where few correctness rules live in SQL |
| 04 Postgres, one DB per service | Separate ownership; no cross-service joins | Joins and transactions across schemas would be trivial in one DB | The services aren't really separate (one team, one release), or reporting needs joins (then use a replica or warehouse instead) |
| 05 Money as `long` minor units | Exact integer arithmetic; flooring at explicit conversions | `BigDecimal` carries scale and currency precision | Multi-currency with sub-minor precision (FX rates) |
| 06 Append-only double-entry ledger + cached wallet | Every coin is traceable; corrections are new journals; reconciliation is possible | Twice the writes; a balance column alone is simpler | No audit or regulatory need, and the balance is not money-like |
| 07 Coin lots, FEFO | Expiry per earn, oldest-expiring spent first | Lots add rows and lock work on every spend | Coins never expire, or expire all at once per period |
| 08 Pessimistic wallet row lock | Short transactions, contention per user, simple to reason about | Optimistic `@Version` avoids holding locks | Contention per wallet is rare and retries are cheap |
| 09 Own small rules engine | Rules are data: conditions, stacking, atomic monthly caps | Drools or a DMN engine gives business users a UI | Hundreds of rules owned by non-engineers |
| 10 Kafka | Replayable log, per-key order, consumer groups | RabbitMQ or SQS are simpler to run | Task queues with no replay or ordering need |
| 11 JSON with a versioned envelope | Readable, no registry to run | Avro or Protobuf give enforced schemas and compact bytes | Many producers and consumers across teams, so you need a schema registry |
| 12 Topics, keys, ordering | Key by `card_id` and aggregate id; 6 partitions | More partitions give more parallelism | Throughput needs it. Choose the count up front, because changing it remaps keys |
| 13 Outbox, polling publisher | No dual write; nothing extra to operate | CDC (Debezium) gives commit-order, low-latency publishing | High volume or tight latency |
| 14 Consumer dedupe + retry topics + DLQ | Effect happens once; no partition stalls | Blocking retries keep strict order | Strict per-key order matters more than throughput |
| 15 Orchestrated saga | One visible state machine, a pure decision table, recovery from the DB | Choreography means no central component | 2-3 steps owned by different teams |
| 16 Synchronous REST steps with idempotency keys | Simpler tests and debugging; the DB-driven orchestrator gives durability anyway | Async command/reply over Kafka decouples availability | Long-running steps, or participants that can't take synchronous load |
| 17 Fare-bucket counters | One row per bucket; the invariant is one CHECK | Seat rows allow seat maps | Seat selection is part of the product |
| 18 Hold rows + `expires_at` + sweeper | Postgres is the only truth; a crash loses nothing | Redis TTL is instant and cheap | Holds don't need to be durable, or seats live in Redis anyway |
| 19 Authorize-then-capture via a simulator | Money is reserved, not taken, until the ticket exists | Direct sale is one call | Instant digital goods with nothing to fail after payment |
| 20 Idempotency-Key + table | Exact replay; key reuse with a different body is detected | A unique constraint alone is simpler | Clients can't send keys; then use a natural key |
| 21 RS256 JWT issued by rewards | Verifiers can't mint tokens; no per-request call | Opaque tokens revoke instantly | Instant revocation matters more than one call per request |
| 22 Redis token bucket | Atomic Lua, shared across instances | An edge or gateway limiter needs no code | You have an API gateway; keep app limits for per-user business rules |
| 23 Resilience4j: timeouts, retries, breaker, bulkhead | Policy visible in code, testable with WireMock | A service mesh does it without code | Many polyglot services |
| 24 Micrometer + Prometheus + Grafana + structured logs | Standard and cheap; tracing was an ADR-24 stretch goal, not built | OpenTelemetry from day one gives traces across the saga | Debugging cross-service latency. That is the first gap I'd close |
| 25 Testcontainers-first | Real Postgres and Kafka semantics in tests | Slower; needs Docker | Pure logic. Those tests stay plain unit tests (`*Transitions`) |
| 26 Redis cache-aside for search | Measured at 1,000 requests/s: 765 vs 59,792 DB commits, Postgres CPU 1% vs 14% | Staleness up to 45 s ± 15 s | Results must be exact; never for seat truth |
| 27 Flutter client | Planned, **not built** (Flutter wasn't installed; S28-S31 skipped) | n/a | n/a |
| 28 Maven multi-module monorepo | Atomic cross-module changes; one build | Polyrepos give independent release cadence | Separate teams own separate services |
| 29 Flyway | Versioned SQL owned by each service | Liquibase has rollbacks and formats | You need generated, database-agnostic changelogs |
| 30 Injected `Clock`, UUIDv7 | Deterministic tests; time-ordered ids with good index locality | Random v4 or bigserial | A bigserial is fine inside one DB; v4 when ids must not leak timing |
| 31 Docker Compose only | One command, laptop-sized | Kubernetes is closer to production | Multi-node deployment, autoscaling, rolling updates |

### What breaks first at 100x

The order comes from what S26 *measured* saturating, then from reasoning.

1. **The booking connection pool and saga throughput.**
   - Measured: at 80 bookings/s offered, Hikari was at 10/10 with about 200 threads waiting, and sagas completed at about 19-22/s.
   - Raising the kick-off threads from 4 to 16 barely helped (18.9 vs 21.8/s).
   - Fix: size the pool against Postgres, take polling off the hot path (SSE), and run more booking instances, since the recovery runner and the claims already allow that.
2. **Client polling.** Measured to amplify overload. Fix: push the status, and add `Retry-After` on GET.
3. **Hot fare-bucket rows on popular flights.** Every hold on a bucket serialises. Fix: split the counter into sub-buckets.
4. **The single outbox publisher per service** (an advisory-lock leader). Fix: partition the outbox by aggregate hash with one leader per partition, or switch to CDC.
5. **Kafka partitions.** 6 partitions caps rewards consumer parallelism at 6. Fix: choose a larger count now, before keys are live.
6. **One Postgres for three databases.** Fix: one instance per service, read replicas for search and reads, partitioned `ledger_entries`, `outbox`, `processed_messages` by time.
7. **Rewards at very large scale.** Shard by `user_id`. The wallet, lots and reservations are all per user; the system ledger accounts would need per-shard sub-accounts.

### What I'd change for production

- **Kafka:** replication factor 3 with `min.insync.replicas=2`. The topics here use 1 replica.
- **Databases:** managed Postgres with PITR backups, separate instances per service.
- **Keys and identity:** JWT keys in a KMS with rotation by `kid`; a real IdP; mTLS between services.
- **Webhooks:** a booking-side receiver (verify the signature, dedupe on `Webhook-Id`), and secret rotation. Signing exists; the receiver doesn't.
- **Payments:** reconciliation against the acquirer's settlement files. Today's job is report-only and checks live gateway state (`PaymentReconciliation`). It was added after S26 found one stray AUTHORIZED payment from a manual demo.
- **Observability:** OpenTelemetry tracing across the saga.
- **Events:** a schema registry.
- **Data:** PII retention rules.
- **CI:** CI and the OWASP scan running for real. They have **never run on GitHub**, because the branch was never pushed.

---

## 2. The six invariants: where each is enforced, and how it is tested

The e2e checker (`e2e-tests/.../support/Invariants.java`) checks all six across the three databases after **every** fault scenario. `E99InvariantCheckerSelfTest` plants violations to prove the checker can catch them.

| # | Invariant | Database | Code | Job | Tests |
|---|---|---|---|---|---|
| 1 | **Inventory:** never oversold; `available + active holds + confirmed = total` | `CHECK (seats_available >= 0 AND seats_available <= seats_total)`; `UNIQUE` hold per booking | Conditional decrement in `FareBucketRepository`; confirm checks `expires_at > now` | `HoldSweeper` (SKIP LOCKED; expire and restore in one transaction) | `HoldServiceTest.fiveHundredConcurrentHoldsOnThirtySeatsExactlyThirtyWin`, `HoldExpiryTest.expiryVersusConfirmAlwaysResolvesToExactlyOneOutcome` (1000 iterations, skewed clocks), `concurrentSweepersNeverExpireOrRestoreTheSameHoldTwice`, e2e E05 |
| 2 | **Ledger:** balanced and append-only | Triggers `trg_entries_immutable` and `trg_journals_immutable` (`forbid_mutation`); `UNIQUE (source_type, source_id)`; `CHECK (amount > 0)` | `Journal` refuses to build an unbalanced journal (`UnbalancedJournalException`) | `ReconciliationService` (nightly, report-only) | `LedgerServiceTest` (update and delete rejected by trigger; unbalanced never reaches the DB; `globalLedgerStaysBalancedAcrossManyRandomJournals`) |
| 3 | **Wallet:** `available = sum(lot.remaining)`; `reserved = sum(RESERVED)`; `available + reserved = ledger balance`; never negative | `CHECK (available >= 0)`, `CHECK (reserved >= 0)`, `CHECK (remaining between 0 and original)` | Lock order: advisory lock, then wallet row (`FOR UPDATE`), then lots (FEFO) | Coin expiry every 1 min; `ReservationSweeper` every 30 s | `ReservationServiceTest.twoHundredParallelReservesOnBalanceForExactlyFiftySucceedExactlyFifty`, `concurrentCreditsToTheSameUserStayConsistent`, `concurrentExpiryRunsExpireEachCoinExactlyOnce` |
| 4 | **Idempotency:** one effect per intent | `processed_messages.event_id`, `idempotency_keys`, `bookings UNIQUE (user_id, idempotency_key)`, `coin_reservations.booking_ref UNIQUE`, `card_transactions.external_txn_id UNIQUE` | `IdempotentExecutor`; saga keys `saga-<id>-<op>` | n/a | `concurrentRequestsWithTheSameKeyCreateOneBooking`, `concurrentReservesWithOneKeyCreateOneReservationAndAllGetIt`, duplicate-Kafka tests, e2e E02 |
| 5 | **Saga ends clean:** no orphan hold, reservation or authorization | `saga_instances` state + version | `SagaTransitions` (pure); compensation by reference with tombstones | 1 s recovery runner; hold and reservation sweepers as backstops | `concurrentWorkersOnOneSagaRunTheStepOnce`, `concurrentRunnersFinishEverySagaOnceWithOneEventEach`, e2e E02-E04 (kill booking, rewards or payment mid-step) |
| 6 | **Money in integer minor units** | Every money column is `BIGINT` (the e2e checker queries `information_schema`) | `Money` (`multiplyExact`, bps math that floors) | n/a | `MoneyTest`; e2e checker |

Every concurrency test had a **break-it check**: remove the safeguard (the lock, the guard, the unique key), watch the test fail, then restore it. The commits say so.

---

## 3. Failure walkthroughs (whiteboard these)

### 3.1 Payment timeout after the gateway succeeded

```
booking ── authorize(key=saga-<id>-authorize-payment) ──▶ gateway: AUTHORIZED, commits
booking ◀── (response lost / read timeout 2 s) ──────────  RemoteResult.Unavailable(maybeExecuted=true)
booking: StepResult.Retry → backoff → same call, same key ─▶ gateway replays stored result: AUTHORIZED
booking: PAYMENT_AUTHORIZED → ISSUE_TICKET → ...
```
If retries run out before the pivot, compensation calls `voidByReference(bookingId)`. It voids whatever exists under that merchant ref, or answers "nothing to void", and it leaves a tombstone so a late original is refused. Tested by e2e `E02.anAuthorizationWhoseResponseIsLostIsReplayedNotRepeated` and `SagaStepsTest`.

### 3.2 The hold expires during payment

- Before authorizing, `AuthorizePaymentStep` extends the hold, up to its 15 min hard cap (the TTL is 10 min).
- If the hold has already gone, the step fails with HOLD_EXPIRED **without** authorizing.
- If it expires later, the confirm (`expires_at > now`, under the row lock) fails. The saga compensates in reverse: void the payment, release the coins, release the hold (a no-op, since the sweeper already restored the seats).
- The sweeper's lag (up to about 5 s) only delays resale. It can never let an expired hold be confirmed: the 1000-iteration race test proves exactly one outcome per hold.

### 3.3 The consumer crashes after the DB commit, before the ack

- One DB transaction holds: the `processed_messages` insert, the transition, the earn or clawback, and the outbox row. The offset is acknowledged only after commit (`ack-mode: manual`).
- After the crash, the partition is reassigned and the record redelivered. `tryInsert` hits `ON CONFLICT DO NOTHING`, the outcome is DUPLICATE, and the consumer acks without applying anything.
- The effect happens once; the delivery happened twice.

### 3.4 The outbox publisher crashes

- **Before sending:** the rows stay unpublished, and the next leader (advisory lock) sends them.
- **After sending, before marking sent:** they are re-sent, and the consumers dedupe on `event_id`. That is at-least-once, by design.
- Order is preserved because only the lock holder publishes and a batch stops at the first failed send.
- Alert on outbox age (`docs/runbook.md`).
- e2e `E03.withKafkaFrozenBookingsStillConfirmAndTheirEventsAreSentAfterwards` checks that Kafka is not on any request path.

### 3.5 A duplicate booking request

- **The same `Idempotency-Key`, sequential:** the stored 202 is replayed with `Idempotent-Replayed: true`.
- **Concurrent:** the second request gets 409 `IDEMPOTENCY_KEY_IN_PROGRESS`.
- **A different body:** 422 `IDEMPOTENCY_KEY_REUSED`.
- The backstop is `UNIQUE (user_id, idempotency_key)` on `bookings`. The key row, the booking, the passengers, the first saga row and the stored response all commit in one transaction.
- Test: `concurrentRequestsWithTheSameKeyCreateOneBooking`.

### 3.6 A wallet double-spend attempt

- Two bookings reserve coins at the same time. Each `reserve` first takes an advisory lock on its own `booking_ref` (`CoinReservationRepository`), then `SELECT ... FOR UPDATE` on the user's wallet row (`WalletRepository`). The wallet lock is what serialises them.
- The second sees the reduced `available` and gets `INSUFFICIENT_COINS`.
- One reservation per `booking_ref` (UNIQUE) makes a retried reserve return the existing reservation.
- `CHECK (available >= 0)` is the last line of defence.
- Tests: the 200-threads-for-50-coins test, and e2e `E05.tenBuyersForThreeSeatsWithCoinsForOnlyTwo`.
