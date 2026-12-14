# Handoff audit (2026-12-12)

Branch: `handoff/s10-onward`, cut from `main` at `a57fcb0` (tag `session-09`).

## Environment
| Check | Result |
|---|---|
| `java -version` | OpenJDK 21.0.12.1 |
| `mvn -v` | Maven 3.9.16 |
| `docker compose version` | v5.5.1 (engine 29.7.2) |
| `make up` | all 4 containers healthy |
| `mvn -B verify` | **BUILD SUCCESS** |
| k6 / jq | installed |
| Flutter | **not installed** (needed only for S28-S31, which are stretch) |
| Machine | Apple M1, 8 cores, 8 GiB RAM (recorded for S26 benchmarks) |

## Test counts (from Maven's "Tests run" lines)
| Module | Tests | STATE.md said |
|---|---|---|
| platform-commons | 42 | 42 |
| events-contract | 17 | 17 expected, "NOT YET RUN" |
| rewards-service | 119 | 119 expected, "NOT YET RUN" |
| booking-service | 2 | not listed |
| payment-simulator | 2 | not listed |
| spend-simulator | 12 | 12 |
| **Total** | **194** | |

## Migrations compared with blueprint DDL
- **rewards (V001-V003):** every table, index, trigger and function in blueprint 5.5 exists. The cross-cutting tables live in V001, as documented in its header.
- **booking / payment (V001 only):** only `outbox`, `processed_messages` and `idempotency_keys` exist. The booking tables from 5.6 are S15 scope, so their absence is expected.

## Session classification
| Session | Status | Evidence / gap |
|---|---|---|
| S1 Skeleton, Compose, CI | DONE | Smoke tests in each service, CI runs `mvn -B verify`. The `make e2e` target is deferred to S23, when the module exists |
| S2 Money, IDs, Clock, errors | DONE (note added) | Code and tests existed. `docs/notes/money-and-time.md` was missing; written in this audit |
| S3 Outbox, dedupe, idempotency | DONE | `OutboxRepositoryTest` proves rollback; `IdempotencyServiceTest` covers the concurrent key case |
| S4 Ledger | DONE | |
| S5 Wallet + lots | DONE (tag added) | Delivered inside the `session-06` commit, so it had no tag. `session-05` is now tagged on that commit |
| S6 Reserve/commit/release/clawback | DONE (note added) | The 200/50 test exists and passes. `docs/notes/concurrency-wallet.md` was missing; written in this audit |
| S7 Rule engine | DONE | Concurrent cap test exists |
| S8 events-contract + simulator | DONE | |
| S9 Txn state machine + earn | DONE | Tests had never been run; they all pass now (17 / 119) |
| S10-S35 | MISSING | No Kafka consumer, publisher, jobs, auth, APIs, booking domain, saga, e2e, observability, load tests, client or final docs |

Not tied to one session:
- ADR files exist for 01, 02 and 28-31 only. The build plan required only those at S1. The rest (03-27) are due by S32. I will write each ADR when its session first relies on it. **Resolved at S32: all 31 ADR files exist.**
- `.gitignore` doesn't cover key material. This will be fixed in S12, before any key handling exists.

## Discrepancies between STATE.md and reality (fixed in STATE.md)
- The S9 tests were marked "NOT YET RUN": they run green.
- The "S9 code written without a compiler; expect fix-ups" item is resolved.
- booking-service and payment-simulator test counts were missing.
- The doc paths changed: `docs/blueprint.md` and `docs/BUILD_PLAN.md`, moved (not copied) from `docs/blueprint/`.

## Ordered work plan
Follows the plan's order, with the MVP cut line from HANDOFF 5.1:
1. S10 Idempotent Kafka consumer, retry topics, DLQ, replay tool
2. S11 Outbox publisher, expiry job, reservation sweeper, reconciliation
3. S12 Auth (users, RS256 JWT, refresh rotation, service tokens)
4. S13 Rewards REST API + internal reservation endpoints
5. S14 Payment simulator with chaos knobs
6. S15-S18 Booking core
7. S19-S23 Saga, then the e2e invariant suite
8. S26 Load numbers (k6, measured on the machine above)
9. S32 README, architecture, runbook; S35 interview notes
10. Then, if time allows: S24, S25, S33, S34, S27. Flutter (S28-S31) needs the SDK installed.

## Needs from the human
- **Branch workflow:** work happens on `handoff/s10-onward`, with session tags on that branch. Tell me if you'd rather I commit straight to `main`, as earlier sessions did.
- **Flutter SDK:** install it only if you want S28-S31. Otherwise those sessions are cut.
- Nothing else blocks right now. JWT signing keys will be generated locally at runtime or test time and never committed.

## Progress log
| Session | Commit / tag | Notes |
|---|---|---|
| S10 | `session-10` | Consumer, retry topics, DLQ, replay. Separate fix: the spend-simulator jar was not executable (`1702506`) |
| S11 | `session-11` | Outbox publisher, expiry, sweeper, reconciliation. Separate fix: the commit/release race in ReservationService (`bb8e3c1`), found while designing the sweeper |
| S12 | `session-12` | RS256 JWT auth, refresh rotation with reuse detection, Redis denylist, service-token chain, ProblemDetail 401/422. Key files via `make keys` (never committed) |
| S13 | `session-13` | Rewards REST API (wallet, lots, statement, transactions; keyset cursors), internal reserve/commit/release with Idempotency-Key, OpenAPI, Bruno collection, demo script. Separate fix: commit past TTL (`eedfc13`) |
| S14 | `session-14` | Payment simulator: auth/capture/void/refund state machine, Idempotency-Key, void-by-reference tombstones, seeded chaos (503, decline, dropped response, duplicate webhooks), outbox webhooks |
| S15 | `session-15` | Booking schema (blueprint 5.6), idempotent 90-day flight seeder, search with Redis cache-aside (TTL jitter, single-flight, fail-open), EXPLAIN index check |
| S16 | `session-16` | Fare-bucket conditional decrement, holds (create idempotent per booking, confirm only while live, release, extend to hard cap), invariant-1 query |
| S17 | `session-17` | Scheduled hold sweeper (SKIP LOCKED batches, metrics), expiry-vs-confirm race x1000, concurrent sweepers. Separate fix: flaky client-timeout assertion in a payment test (`22dccde`) |
| S18 | `session-18` | POST/GET /api/bookings: 202 accepted-then-async, IdempotentExecutor per user, coin pre-check (fail-open, skipped on replay), owner-only reads with saga timeline, keyset history, user-JWT validation with the rewards public key. Separate fix: RequestHasher and java.time (`e8fa4b5`) |
| S19 | `session-19` | Saga state machine (pure transition table), DB-driven orchestrator: version+lease claim, step outside tx, version-guarded record, compensation in reverse, pivot semantics, backoff, append-only step log, recovery runner. Fake steps only |
| S20 | `session-20` | RewardsClient/PaymentClient ports + REST adapters behind Resilience4j retry/breaker/bulkhead, Ok/Rejected/Unavailable(maybeExecuted) classification, attempt-independent keys, WireMock tests. Prerequisite in rewards: release by booking_ref with tombstones, EXPIRED = released (`1cc661b`) |
| S21 | `session-21` | Real saga steps S1-S5: hold, reserve coins (TTL), authorize (extends hold first), pivot = confirm hold + PNR under savepoint + tickets in one tx; compensations release/void by reference. Tests on Postgres incl. 20-way PNR collision race |
| S22 | `session-22` | Commit-coins and capture steps (retry forever after the pivot), outcome events through the outbox in the terminal record tx, saga kick-off + 1s recovery runner + outbox publisher wired, booking.saga.stuck gauge; crash-before/after-every-step recovery tests |
| S23 | `session-23` | e2e-tests module (profile e2e, `make e2e`): real jars as processes on Testcontainers infra; kill -9 / SIGSTOP / payment chaos / Kafka pause / contention scenarios; cross-DB checker of all 6 invariants with its own break-it suite; docs failure-modes, testing-strategy, demo-script, e2e-report |
| S24 | `session-24` | Prometheus endpoint + histograms in all services, booking/rewards/payment business metrics (saga step timer, stuck/in-flight/outbox gauges, wallet lock wait, payment operations after commit), JSON logs with correlation/user/saga/booking MDC, PII-not-logged tests + redacted request records, Prometheus alerts + 2 provisioned Grafana dashboards (validated live). Deviation: Boot structured logging (ADR-24 file) |
| S25 | `session-25` | Redis Lua token bucket in commons (atomic, injected clock, policy per rule), per-service rules (login/register per IP fail closed; rest fail open), 429 + Retry-After / 503, security headers, ArchUnit rules in 4 modules (found + fixed a booking package cycle, `d57b95d`), OWASP dependency-check profile + scheduled CI job (not run locally: NVD), Nginx edge (validated live; fixed an X-Forwarded-For spoof found in the check). Deviation: ArchUnit core instead of its JUnit engine (ADR-25 file); ADR-22 file |
| S26 | `session-26` | k6 search + create-booking scripts (smoke/constant/ramp/spike/soak, open model), service/prepare/saga-latency/spend-bench scripts, loadtest profile, cache on/off switch, CI load-smoke job (not yet run on GitHub). Measured on the M1 (benchmarks.md): cache cuts booking_db commits 78x at 1000/s; booking saga saturates between 40 and 60/s and degrades past it (serial recovery runner); spend 328 events/s; invariants held after ~24k bookings. Soak inconclusive (swap). Deviation: spend producer is the simulator, not k6 (no Kafka in stock k6) |
| S32 | `session-32` | README rewritten (invariants, quick start, measured results, limitations), architecture.md (Mermaid), ADR files 03-11 and 27 (all 31 now exist), runbook per alert, repo-structure, API index, glossary. Fresh-clone check found the broken `mvn spring-boot:run` quick start -> fix `f2d107e` (make run). During the check, `docker compose down -v` in the clone deleted the shared local pgdata volume (compose name is pinned; local generated data only); the demo was re-verified on the empty volume |
| S33 | `session-33` | docs/interview/s33-java-spring-db.md: Java concurrency and the JMM, modern Java, Spring core, transactions, JPA (conceptual), Postgres isolation and locking, indexes and pooling, DS&A, testing; each in the 8-part format, tied to project files and S26 measurements |
| S34 | `session-34` | docs/interview/s34-distributed-systems.md: Kafka, delivery semantics, distributed theory, 2PC/saga/TCC, outbox/CDC/ES/CQRS, resilience and rate limiting, caching/sharding, API design, security, payments and travel domains; claims checked against the code (gaps stated: no webhook receiver, no payment reconciliation, no sharding) |
| S35 | `session-35` | docs/interview/: README (index + cheat sheet), s35-project-defense.md (ADR-01..31 argued both ways, what breaks at 100x from measurements, production changes, six invariants with DB/code/job/tests, six failure walkthroughs), s35-system-design.md (10 designs, 30 follow-ups; estimates labelled as assumptions), s35-behavioural.md (7 STAR stories from real events in this build, incl. the volume deletion), resume.md (measured-only bullets, simulated statement, 60 s and 3 min pitches). S28-S31 (Flutter) and OpenTelemetry tracing (ADR-24 stretch) not done |
| S27 (stretch, one item) | `session-27` | Velocity rules on bookings with a Redis weighted sliding-window log (commons SlidingWindowLimiter + Lua; distinct cards and cash per user per 24 h; 429/422; fail open), TooManyRequestsException -> 429; break-it checks on the script and the controller call. After S35: cancellation/refund saga (reopened saga, CANCEL steps, rewards refund-by-booking-ref, e2e E06; docs/notes/cancellation.md). Debezium CDC and async saga transport not done |

## Blockers
None.
