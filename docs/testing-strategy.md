# Testing strategy

This project is about correctness under failure, retries and concurrency, so the tests are built around **invariants** (HANDOFF 3.2) rather than code coverage. Each layer below catches something the layer above cannot. Everything runs against real infrastructure in containers: there is no H2 and no Kafka mock.

| Layer | What it proves | Tools | Examples | Run with |
|---|---|---|---|---|
| Pure logic | Decisions are correct for every input, including illegal ones | JUnit 5 + AssertJ; no Spring, no DB | `TxnTransitionsTest`, `SagaTransitionsTest` (the whole table), `PaymentTransitionsTest`, `MoneyTest`, `RuleEngineTest`, `SagaBackoffTest` | `mvn test` |
| Repository and service on Postgres | SQL, constraints, locks and transactions behave as designed | Testcontainers `postgres:16-alpine`, Flyway migrations, an injected `MutableClock` | `LedgerServiceTest`, `WalletServiceTest`, `HoldServiceTest`, `IdempotencyServiceTest`, `SagaStepsTest` | `mvn test` |
| Concurrency | Races resolve to exactly one winner and the invariants still hold | Real threads released together by a `CyclicBarrier` (parties = pool size), HikariCP, repeated runs (x200, x1000) | 500 holds for 30 seats; expiry vs confirm x1000; release vs late reserve x200; 20-way PNR collision; 20 concurrent saga runners | `mvn test` |
| Crash consistency | Losing a worker at any point does not lose or duplicate an effect | An `Error` thrown around a real step: the claim committed, the record did not (what `kill -9` leaves) | `SagaRecoveryTest` (before and after the effect of every step, during compensation) | `mvn test` |
| Messaging | At-least-once delivery yields an exactly-once *effect* | Testcontainers Kafka (`cp-kafka:7.6.1`), duplicate and out-of-order events, retry topics, DLQ | `CardTransactionConsumerIntegrationTest`, `OutboxPublisherTest`, `KafkaPublishingIntegrationTest` | `mvn test` |
| HTTP edge | Status codes, problem+json, auth, idempotent replays, timeouts and the breaker | `@SpringBootTest` on a random port; WireMock 3 standalone for remote services | `BookingApiIntegrationTest`, `RewardsApiIntegrationTest`, `PaymentApiIntegrationTest`, `ResilientClientsTest` | `mvn test` |
| Rate limits | Bursts get 429 with the right `Retry-After`, keys are isolated, concurrent callers cannot overdraw a bucket, and a Redis outage follows each rule's policy | Testcontainers Redis, `MutableClock` for refill, a stopped container for the outage | `RateLimiterTest`, booking `RateLimitIntegrationTest`, `LoginRateLimitIntegrationTest` | `mvn test` |
| Architecture | Codebase rules hold without a reviewer: no wall clock, constructor injection, no JPA, pure `*Transitions`, no cross-service code, no package cycles | ArchUnit core rules checked from Jupiter tests (ADR-25) | `ArchitectureTest` in commons, rewards, booking, payment | `mvn test` |
| System (e2e) | The three real services together keep all six invariants under crashes, hangs, outages, chaos and contention | Built jars as OS processes; `kill -9`, SIGSTOP, payment chaos, `docker pause`; a cross-database invariant checker | `E01`-`E05`; `E99` checks the checker | `make e2e` |

## Rules

- **Determinism.** Time comes from an injected `java.time.Clock` (`MutableClock` in tests), and randomness from a seeded generator where it matters (payment chaos, spend simulator, backoff jitter). A test that waits on wall time polls a condition with a deadline and never sleeps for a fixed guess, except where the scenario needs time to pass (e2e: "at least one more retry").
- **Break-it check.** Every concurrency, idempotency or invariant test was run once with its safeguard removed, to confirm it fails, and then restored. The commit message records what was removed and how the test failed. A test that cannot fail proves nothing. The e2e checker has its own break-it suite (`E99`).
- **Assert what you own.** Containers are shared within a test class. Tests assert on their own rows ("my booking", "my messages") and never on global counts that another test could change.
- **Fakes only at a boundary that is tested elsewhere.** `SagaStepsTest` and `SagaRecoveryTest` use in-memory rewards and payment fakes, because the HTTP adapters have their own WireMock tests and the real services meet in the e2e suite.
- **Trust Maven's own "Tests run" line** for counts. `docs/STATE.md` records the verified count after each session.

## What is not tested (yet)

- **Load and latency in CI.** k6 runs in CI in smoke mode only (behaviour, not numbers). The measured results come from one laptop, with their caveats: docs/benchmarks.md. A soak on a quiet machine, virtual threads and multiple instances are still unmeasured.
- **Postgres failover or loss.** Each service has a single database, and there is no replication.
- **Network faults below HTTP** (packet loss, partitions between particular pairs). Hangs and crashes are covered; Toxiproxy-style faults are not.
- **Clock skew between services.** All containers share the host clock.
