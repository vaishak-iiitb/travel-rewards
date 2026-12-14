# HANDOFF: Finish the Travel Rewards & Booking Engine

> Brief for Claude Code taking over this in-progress project. Read it fully, then follow **Section 2 (Audit)** before writing any code.
> Note (2026-12-12): the source documents were moved (not copied) to `docs/blueprint.md` and `docs/BUILD_PLAN.md` so only one copy of each exists.

---

## 1. Mission and source of truth

### 1.1 Mission
Finish a simulated travel-card platform: **card spend → reward coins (double-entry ledger, FEFO lots) → flight booking paid with coins + money via an orchestrated saga**, correct under failure, retries, crashes and concurrency. Deliverable is a repo a reviewer can clone, run with `make up`, demo, and whose claims are backed by tests and **measured** numbers.

Target audience for the finished repo: backend interviewers (Java/Spring, fintech/travel). Correctness and defensibility matter more than feature count.

### 1.2 Source documents (read these first)
| File | Role |
|---|---|
| `docs/blueprint.md` (originally `travel-rewards-engine-blueprint.md`) | Architecture, requirements, invariants, 31 ADRs, class/ER diagrams, DDL |
| `docs/BUILD_PLAN.md` (originally `PROJECT_BUILD_PLAN.md`) | Session-by-session plan S1-S35 with goals, deliverables, tests, verification, notes |
| `docs/STATE.md` | What actually exists in the repo (may be stale; verify against code) |

**Known gap:** the blueprint file ends at section 5.7. Sections 6-22 (repo structure, per-service detailed design, API design, testing strategy, load testing, milestones, failure catalog, learning topics, interview Q&A, resume guidelines, glossary) are listed in its table of contents but **do not exist**. Generate the ones that matter (see Section 6). Never pretend they existed.

If this file, the blueprint and the build plan conflict, precedence is: **blueprint invariants and ADRs > build plan > this file's suggestions**. If you must deviate from an ADR, write a new ADR file `docs/adr/ADR-NN-<slug>.md` explaining why, do not silently drift.

---

## 2. Step 0: Audit before you build (mandatory)

1. `git log --oneline --decorate` and `git tag` (tags `session-NN` mark completed sessions).
2. Read `docs/STATE.md`, then verify each claim against code (classes exist, migrations exist, tests exist).
3. Run `java -version`, `mvn -v`, `docker compose version`; then `make up` and `mvn -q verify`. Record results.
4. List the Flyway migration files per service and confirm they match the DDL in blueprint 5.5/5.6 (names, constraints, indexes, triggers).
5. For each session S1-S35 in `docs/BUILD_PLAN.md`, classify: **DONE**, **PARTIAL**, **MISSING**, or **BROKEN**.
6. Write `docs/HANDOFF_AUDIT.md`: classification table, build/test status and counts, STATE.md discrepancies (fix STATE.md in the same commit), ordered work list, needs from the human.
7. Commit: `chore: handoff audit`. Do **not** start feature work until the baseline is green. Fix BROKEN/PARTIAL items first, in session order.

---

## 3. Non-negotiable rules

### 3.1 Technical stack (from ADRs)
- Java 21, Spring Boot 3.x, Maven multi-module monorepo. Modules: `platform-commons`, `events-contract`, `rewards-service`, `booking-service`, `payment-simulator`, `spend-simulator`, later `e2e-tests`, `load-tests` (k6), `mobile` (Flutter).
- Persistence: **Spring `JdbcClient` + Flyway + PostgreSQL**. No JPA, no H2, ever. One database per service; no service reads another's tables.
- Money: `long` minor units (paise). No `double`/`float`; no `BigDecimal` on persisted paths. Rates in basis points; floor rounding; `Math.multiplyExact`.
- Time: inject `java.time.Clock`; never call `Instant.now()` in domain logic. UTC `timestamptz`.
- IDs: UUIDv7 for primary keys.
- Messaging: Kafka (KRaft), JSON envelope, manual offset commit, dedupe-in-same-transaction, retry topics, DLQ.
- Resilience4j for timeouts/retry/breaker/bulkhead; Micrometer + Prometheus + Grafana; Testcontainers for all integration tests.

### 3.2 Six invariants (never weaken; every relevant feature gets a test)
1. **Inventory:** `seats_available >= 0` and `available + active holds + confirmed = total` per fare bucket.
2. **Ledger:** per journal `sum(debit) = sum(credit)`; ledger rows are append-only.
3. **Wallet:** `available = sum(unexpired lot.remaining)`; `reserved = sum(active reservations)`; `available + reserved` equals ledger balance of the user's coin account.
4. **Idempotency:** applying a message/request N times equals once.
5. **Saga:** every saga ends `CONFIRMED` or `COMPENSATED/FAILED` with no orphaned hold, reservation or authorization.
6. **Money:** integer minor units everywhere.

### 3.3 Honesty rules
- Everything is simulated. Never claim real card networks, PCI-DSS, KYC, real airline/GDS integration.
- **Never write a performance number you did not measure.** Benchmarks must record machine specs, commands and date.
- Do not claim exactly-once delivery; claim exactly-once **effect** via idempotent consumers.
- Document known limitations in the README rather than hiding them.

---

## 4. Working protocol (every session)

1. **Plan first.** 5-10 line plan (files, tables, risks) in the commit body or a `docs/notes/` draft. Keep scope to the session in `BUILD_PLAN.md`.
2. **Small commits.** One logical change per commit, conventional-commit style (`feat(rewards): ...`, `test(booking): ...`).
3. **Tests with the code.** Concurrency tests use real threads + `CyclicBarrier`/`CountDownLatch` against real Postgres via Testcontainers. Deterministic (fake `Clock`, seeded RNG).
4. **Break-it check.** After a concurrency/idempotency/invariant test passes, temporarily remove the safeguard and confirm the test **fails**, then restore it. Note it in the commit.
5. **Verify green** (`mvn -q verify` for the module, plus any listed command) before moving on.
6. **Notes.** The session's `docs/notes/*.md` file(s), with a "Design choices and trade-offs" section.
7. **Update `docs/STATE.md`** (under ~250 lines).
8. **Tag** `git tag session-NN` after a green commit.
9. **Do not refactor unrelated code.** Defects in earlier work: separate `fix:` commit with a regression test.
10. **Ask the human only for things you cannot decide or do** (real machine specs, secrets, installing Flutter).

### 4.1 Failure protocol
On a red build: read the full error, state the root cause in 2-3 sentences, apply a minimal patch, re-run. If stuck after 3 attempts, write what you tried to `docs/HANDOFF_AUDIT.md` under "Blockers" and move to an independent task.

---

## 5. Remaining work (acceptance criteria; full detail in `docs/BUILD_PLAN.md` section 4)

### Phase 0-1: Foundations and Rewards core (S1-S7)
- **S1** Monorepo, Compose, Makefile (`up down test build logs e2e`), CI running `mvn verify`, health endpoints.
- **S2** `Money`, UUIDv7, `Clock` bean, ProblemDetail error model, correlation-id filter.
- **S3** Outbox, `processed_messages`, `IdempotencyService` (6 Stripe-style rules); outbox row rolls back with business tx.
- **S4** Ledger, idempotent `LedgerService.post`, append-only triggers.
- **S5** Wallet + lots + FEFO credit; wallet equals sum(lots).
- **S6** Reserve/commit/release/clawback by `booking_ref`. **200 parallel reserves with balance for exactly 50 → exactly 50 succeed.**
- **S7** Rule engine; concurrent cap consumption never exceeds max.

### Phase 2: Rewards messaging (S8-S11)
- **S8** events-contract + JSON Schemas + `docs/event-contracts.md`; spend simulator; topics.
- **S9** Transaction state machine, earn on `CLEARED`, clawback on `REFUNDED`, outbox events.
- **S10** Idempotent consumer: manual ack, dedupe+effect in one tx, backoff with jitter, non-blocking retry topics, DLQ with headers, replay tool. Tests: same message x5 = one credit; crash between effect and ack = no double credit; poison message does not block partition.
- **S11** Outbox publisher (`SKIP LOCKED`, sync send, single instance via `pg_try_advisory_lock`), expiry job, reservation sweeper, reconciliation with mismatch metric (detects corrupted wallet).

### Phase 3-4 (S12-S14)
- **S12** Register/login/refresh, RS256 JWT (keys never committed), refresh rotation with reuse detection, service JWT with scopes, owner-only authorization (IDOR tests).
- **S13** Rewards REST API + internal reservation endpoints with `Idempotency-Key`; OpenAPI; `docs/api/rewards.md`; `scripts/demo-rewards.sh`.
- **S14** Payment simulator with chaos knobs (latency, decline %, 5xx %, succeed-but-drop-response, duplicate response), seeded RNG; `void` on unknown auth returns success.

### Phase 5: Booking core (S15-S18)
- **S15** Booking schema, 90-day idempotent seeder, search + Redis cache-aside with TTL jitter, index-usage check.
- **S16** `tryReserve`, `HoldService`. **500 concurrent holds on 30 seats → exactly 30, never negative.**
- **S17** Hold sweeper. **Expiry-vs-confirm race x1000: always exactly one outcome.**
- **S18** `POST /bookings` with idempotency; booking + passengers + saga row in one tx; `total = cash + coins*100`.

### Phase 6: Saga (S19-S23)
- **S19** DB-driven state machine, one step per tx with optimistic `version`, step log, backoff, pivot semantics.
- **S20** Client ports + REST adapters with Resilience4j, stable idempotency keys, error classification. WireMock tests.
- **S21** Steps through the pivot with compensations.
- **S22** Post-pivot steps, recovery scheduler, stuck-saga metric, crash-after-every-step test.
- **S23** `e2e-tests` scenarios with `assertAllInvariants()`; `docs/failure-modes.md`, `docs/demo-script.md`.

### Phase 7 (S24-S27)
- **S24** Metrics, JSON logs, Grafana dashboards, PII-not-logged test.
- **S25** Rate limiting, validation, security headers, OWASP dependency-check, ArchUnit, Nginx.
- **S26** k6 scripts, `docs/benchmarks.md` — **only measured numbers.**
- **S27** Stretch.

### Phase 8: Flutter (S28-S31, stretch) — needs Flutter SDK; ask if unavailable.

### Phase 9 (S32-S35)
- **S32** README, `docs/architecture.md`, complete ADRs, `docs/runbook.md`; fresh-clone verification.
- **S33-S35** Interview notes.

### 5.1 MVP cut line
**S1-S23 + S26 + S32 + S35.** Cut from the end first. Never cut: ledger, wallet concurrency, idempotent consumer, outbox, holds, saga + failure-injection suite, load numbers.

---

## 6. Missing blueprint sections to generate (when the related session is reached)

| Missing section | Write to | When |
|---|---|---|
| 6 Repo & project structure | `docs/repo-structure.md` | S1, refine at S32 |
| 11 API design | `docs/api/*.md` + `docs/api/index.md` | S13, S15, S18, S32 |
| 15 Testing strategy | `docs/testing-strategy.md` | S23 |
| 16 Load testing & benchmarks | `docs/benchmarks.md` | S26 |
| 18 Failure mode catalog | `docs/failure-modes.md` | S23 |
| 19 What to learn | `docs/notes/` index | S33-S34 |
| 20 Interview preparation | `docs/interview/` | S35 |
| 21 Resume, README, honesty | `docs/interview/resume.md` | S35 |
| 22 Glossary | `docs/glossary.md` | S32 |

---

## 7. Definition of done

- [ ] `make up && mvn verify` green from a fresh clone; CI green.
- [ ] All six invariants have automated tests; e2e `assertAllInvariants()` passes after every scenario.
- [ ] Headline concurrency tests pass: 200 reserves/50 coins, 500 holds/30 seats, 1000-iteration expiry-vs-confirm race.
- [ ] Saga survives a crash after every step and every scenario in `docs/failure-modes.md`.
- [ ] Duplicate Kafka messages never double-credit; poison messages reach the DLQ; replay tool works.
- [ ] Dashboards show saga steps, outbox lag, consumer lag, DLQ count.
- [ ] `docs/benchmarks.md` contains only measured numbers with machine specs.
- [ ] README has quick start, diagrams, results, non-goals, honest limitations. Runbook exists.
- [ ] One note per session in `docs/notes/`; ADR files for ADR-01..31 (plus deviations).
- [ ] `docs/STATE.md` accurate; every completed session tagged.
- [ ] No secrets, private keys or real credentials in the repo; `.gitignore` covers keys and local env files.
