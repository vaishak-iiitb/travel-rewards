# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Simulated travel-card platform: card spend -> reward coins -> flight booking paid with coins + money, built for correctness under failure, retries and concurrency. All money and cards are simulated.

## Read first
- `docs/HANDOFF.md`: the brief for finishing the project. It sets the working protocol, the six invariants, the honesty rules and the remaining work. `docs/HANDOFF_AUDIT.md` records the status of each session.
- `docs/STATE.md`: what code exists right now (classes, signatures, migrations, topics, test counts, known issues). Read it before you write code, and check its claims against the code. Don't invent classes it doesn't list.
- `docs/BUILD_PLAN.md`: the work is built in numbered sessions (S1-S35). Each session has a goal, deliverables, tests and notes. Also read the "S<NN> contract" notes in STATE.md.
- `docs/blueprint.md`: requirements, invariants, ADR-01..31, diagrams and DDL. It ends at section 5.7; sections 6-22 never existed. If documents conflict, precedence is blueprint invariants/ADRs > BUILD_PLAN > HANDOFF. To deviate from an ADR, write a new ADR file.
- `docs/architecture.md` (diagrams), `docs/runbook.md` (alerts and procedures), `docs/benchmarks.md` (measured numbers only).
- `docs/adr/`: ADR files. `docs/notes/`: one design note per session, each with a "Design choices and trade-offs" section.

## Session protocol
- Use conventional, one-change commits (`feat(rewards): ...`). Fixes to earlier work go in a separate `fix:` commit with a regression test.
- Every concurrency, idempotency or invariant test needs a break-it check: remove the safeguard, confirm the test fails, restore it, and say so in the commit.
- After a green `mvn -q verify`, update `docs/STATE.md` (under ~250 lines), write the session's notes, commit, then `git tag session-NN`.
- Never weaken the six invariants (HANDOFF 3.2). Everything is simulated: say so. Never write a benchmark number that wasn't measured. Claim exactly-once *effect*, never exactly-once delivery.

## Commands
Docker must be running: the tests use Testcontainers.
```bash
make up            # Postgres :5433, Redis :6379, Kafka :9092, Kafka UI http://localhost:8090
make down | reset  # reset also wipes volumes
make build         # mvn -q -DskipTests package
make test          # mvn -q test
make verify        # mvn -q verify (what CI runs, as mvn -B verify)
make verify-env    # checks the toolchain

# One module plus the modules it depends on (needed: SNAPSHOT siblings are not in ~/.m2)
mvn -pl rewards-service -am test
# One test class / method
mvn -pl rewards-service -am test -Dtest=TxnTransitionsTest -Dsurefire.failIfNoSpecifiedTests=false
mvn -pl rewards-service -am test -Dtest='<TestClass>#<method>' -Dsurefire.failIfNoSpecifiedTests=false

# Run a service (needs make up)
make run / make stop   # after make build + make keys: the 3 jars in the background (rewards :8081, booking :8082, payment :8083), logs in .run/
# `cd rewards-service && mvn spring-boot:run` only works after `mvn -q install -DskipTests` (sibling SNAPSHOTs are not in ~/.m2)
# After make build: publish card-txn events / replay the DLQ (then exits)
make simulate ARGS="--count=500 --duplicate-pct=0.1 --seed=42"
make replay-dlq
make keys          # RSA key pairs into ops/keys (gitignored); services read AUTH_KEYS_DIR
make obs-up        # Prometheus :9090 + Grafana :3000 scraping services on the host (SPRING_PROFILES_ACTIVE=json-logs for JSON logs)
make edge-up       # Nginx edge :8080 -> rewards/booking on the host (nginx -t first); start services with SERVER_FORWARD_HEADERS_STRATEGY=native
mvn -Powasp verify -DskipTests   # OWASP dependency-check (downloads the NVD db; set NVD_API_KEY); CI: dependency-scan.yml
scripts/services.sh start|stop   # the 3 jars in the background, profile loadtest; then scripts/loadtest-prepare.sh and k6 (load-tests/README.md)
make e2e           # builds, then runs e2e-tests (profile e2e): the 3 jars as processes + fault injection, ~3-4 min
./scripts/demo-rewards.sh        # end-to-end API demo (service running with AUTH_KEYS_DIR=ops/keys)
./scripts/service-token.sh       # a 5-min booking-service token for /internal/** calls
./scripts/demo-booking.sh        # earn coins, search, book with a retry (rewards :8081 + booking :8082 running)
```
API references: `docs/api/rewards.md`, `docs/api/payments.md`, `docs/api/booking.md`, `docs/api/booking-search.md`; OpenAPI at `/v3/api-docs` when running.
Trust Maven's own "Tests run" line for test counts.

## Architecture
Maven multi-module monorepo (ADR-28), Java 21, Spring Boot 3.5.0 parent as the BOM. Base package `com.travelrewards.<module>`.
- `platform-commons`: cross-cutting library. Has `Money` (long minor units, bps math that floors), UUIDv7 `Ids.newId(Clock)`, domain exceptions + `GlobalExceptionHandler`, `CorrelationIdFilter`, the transactional outbox (`OutboxRepository`), consumer dedupe (`ProcessedMessageRepository.tryInsert`) and HTTP idempotency keys (`IdempotencyService`).
- `events-contract`: `EventEnvelope<T>`, payload records, `EventJsonMapper` (snake_case), `EventSchemaValidator`. Topics: `card.transactions.v1` (+ `.retry.5s`, `.retry.1m`, `.dlq`), `rewards.events.v1` and `booking.events.v1`.
- `rewards-service` (rewards_db): the core. Its packages are:
  - `ledger`: append-only double-entry journal, idempotent by (source_type, source_id).
  - `wallet`: the coin wallet, FEFO coin lots and TCC reservations (reserve/commit/release/clawback).
  - `rules`: the rule engine with stacking and atomic monthly caps.
  - `api`: user reads (keyset-paginated) and the internal reservation endpoints for the saga, behind `IdempotentExecutor`.
  - `txn`: the card transaction state machine. `TxnTransitions.decide` is pure. `CardTransactionEventHandler.handle` runs one DB transaction: state transition, then earn or clawback, then an outbox event.
- `payment-simulator` (payment_db): a simulated card gateway: authorize/capture/void/refund with Idempotency-Key, and runtime chaos knobs at `/admin/chaos` (see `docs/api/payments.md`).
- `booking-service` (booking_db): flight schedules seeded into 90 days of instances and fare buckets, and public search behind a Redis cache-aside (`docs/api/booking-search.md`); seat holds with a conditional-decrement counter (`inventory`) and a SKIP LOCKED expiry sweeper (`jobs`); `POST /api/bookings` (202, idempotent per user; validates rewards-issued user JWTs with the public key only) writes booking + passengers + the first `saga_instances` row in one transaction (`bookings`, `docs/api/booking.md`). An orchestrated saga (`saga`, `saga/steps`) then drives it to CONFIRMED or FAILED: state in `saga_instances`, one step per claim (version + lease), started right after the 202 and resumed by a 1 s recovery runner in `jobs`; outcomes go out as `booking.events.v1` through the outbox.
- `spend-simulator`: a seeded, deterministic CLI that generates events and creates the Kafka topics.
- `e2e-tests` (only with `-Pe2e`): starts the built jars as OS processes and checks the six invariants across all three DBs after each fault scenario. See `docs/testing-strategy.md` and `docs/failure-modes.md`.

Data flow: spend-simulator -> Kafka `card.transactions.v1` -> rewards consumer (`messaging`) -> handler -> ledger/wallet + outbox -> outbox publisher (`jobs`) -> `rewards.events.v1`. The REST API is JWT-protected (`auth`): user tokens for `/api/**`, service tokens for `/internal/**`.

Each service has its own database in one Postgres instance (`ops/postgres/init.sql` creates them). Each schema is owned by that service's Flyway migrations (`src/main/resources/db/migration`, `V00N__*.sql`).

## Rules for this codebase (settled; don't re-ask)
- Spring `JdbcClient` only (no JPA). Flyway. Postgres via Testcontainers in tests: never H2, never a Kafka mock. Kafka tests use `KafkaContainer` with `confluentinc/cp-kafka:7.6.1`. This image differs from the compose image on purpose.
- Money is `long` paise. 1 coin = Rs 1 = 100 paise. Converting paise to coins floors.
- Tests must be deterministic: inject `java.time.Clock`. Use JUnit 5 + AssertJ.
- Use explicit RowMappers for UUID (`rs.getObject`). Bind `java.sql.Timestamp`, not `Instant`. Use `COUNT(*)::int`.
- Use programmatic `TransactionTemplate` over `DataSourceTransactionManager`. Nested templates on the same DataSource join the outer transaction. `EarnService` has no transaction of its own: it must run inside the handler's.
- Lock order: txn advisory lock -> wallet row -> lot rows. Lots are consumed FEFO. Clawback takes min(requested, available) and reports the shortfall.
- Concurrency tests: above ~80 concurrent transactions, use HikariDataSource (max pool <= 50). The `CyclicBarrier` party count must equal the pool size.
- Static Kafka containers share topics between tests. Assert that "my messages are present", not exact counts.
- Don't add new third-party dependencies without a reason.
- `ArchitectureTest` in each module (ArchUnit core, plain `@Test`s; the ArchUnit JUnit engine runs nothing under Boot 3.5) enforces: no `Instant.now()`/`Clock.systemUTC()`/`Ids.newId()` etc., no `@Autowired` fields, no JPA, pure `*Transitions`, no other-service packages, no package cycles.
- Rate limits (`<service>.ratelimit.*`, ADR-22) are on by default and off in the services' test yml; tests that need them set `<service>.ratelimit.enabled=true`. Login/register fail closed when Redis is down. Booking velocity rules (`booking.velocity.*`, S27: weighted sliding-window log in commons) are off in the test yml too and fail open.
