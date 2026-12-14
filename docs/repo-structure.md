# Repository structure

A Maven multi-module monorepo (ADR-28): Java 21 with Spring Boot 3.5.0 as the parent BOM. The base package is `com.travelrewards.<module>`. `docs/STATE.md` lists the classes and their signatures; this page is the map.

```
travel-rewards/
├── pom.xml                 root: modules, dependencyManagement (ArchUnit), profiles e2e and owasp
├── Makefile                up/down/reset, build/test/verify, simulate, replay-dlq, keys, e2e, obs-up, edge-up
├── docker-compose.yml      Postgres 16, Redis 7, Kafka 3.9 (KRaft), Kafka UI; profiles obs (Prometheus, Grafana), edge (Nginx)
├── platform-commons/       shared library
├── events-contract/        event envelope, payload records, JSON Schemas
├── rewards-service/        :8081 auth, ledger, wallet, rules, card-event consumer (rewards_db)
├── booking-service/        :8082 search, inventory, bookings, saga (booking_db)
├── payment-simulator/      :8083 simulated card gateway with chaos knobs (payment_db)
├── spend-simulator/        CLI: seeded card-event generator, creates the topics
├── e2e-tests/              only with -Pe2e (make e2e): the jars as processes plus fault injection
├── load-tests/             k6 scripts (S26); .data/ is gitignored
├── scripts/                demos, keys, services start/stop, benchmark helpers
├── ops/                    postgres init, prometheus (+ alerts), grafana (provisioned dashboards), nginx, owasp suppressions; keys/ is gitignored
├── .github/workflows/      ci.yml (verify + k6 smoke), dependency-scan.yml (OWASP, weekly)
└── docs/                   see below
```

## Modules

| Module | Packages | What lives there |
|---|---|---|
| `platform-commons` | `money`, `id`, `time`, `error`, `web`, `outbox`, `idempotency`, `security`, `ratelimit` | `Money` (long minor units), UUIDv7 `Ids`, the `Clock` bean, problem+json `GlobalExceptionHandler`, correlation and user MDC filters, transactional outbox and publisher, consumer dedupe, `IdempotentExecutor`, RS256 JWT support, Redis token-bucket rate limiter |
| `events-contract` | `cardtxn`, `rewards`, `booking`, `validation` | `EventEnvelope<T>`, payload records, topic names, `EventJsonMapper` (snake_case), `EventSchemaValidator`, JSON Schemas under `resources/schemas` |
| `rewards-service` | `auth`, `ledger`, `wallet`, `rules`, `txn`, `messaging`, `api`, `jobs`, `config` | Users and tokens; double-entry ledger; wallet, FEFO lots and TCC reservations; rule engine with caps; card transaction state machine and handler; Kafka listeners, retry tiers and DLQ; REST API (user and internal); outbox publisher, expiry, reservation sweeper, reconciliation |
| `booking-service` | `flights`, `cache`, `inventory`, `bookings`, `saga` (+ `steps`), `clients`, `rewards`, `auth`, `jobs`, `config` | Flight seeding and search with Redis cache-aside; seat holds (conditional decrement) and the expiry sweeper; `POST /api/bookings`; the orchestrated saga with its pure transition table; resilient REST clients for rewards and payment; outbox, metrics |
| `payment-simulator` | `domain`, `api`, `chaos`, `webhook`, `config` | Authorize, capture, void and refund with idempotency keys and tombstones; `/admin/chaos` knobs (latency, error rate, declines, lost responses) |
| `spend-simulator` | `com.travelrewards.spend` | Deterministic event sequences (duplicates, reordering, refunds) published to `card.transactions.v1` |
| `e2e-tests` | `support`, scenarios `E01`-`E05`, `E99` | `Stack` (Testcontainers infrastructure plus the jars as processes), the cross-database `Invariants` checker |

Each service owns its schema in `src/main/resources/db/migration/V00N__*.sql` (Flyway, ADR-29), and each has an `ArchitectureTest` (S25) that enforces the codebase rules.

## Docs

| Path | What |
|---|---|
| `README.md` | Pitch, quick start, results, limitations |
| `docs/architecture.md` | Diagrams: context, containers, earning, the booking saga, inventory |
| `docs/adr/ADR-01..31.md` | One file per decision, with deviations from the blueprint |
| `docs/notes/*.md` | One design note per session, each with "Design choices and trade-offs" |
| `docs/api/` | REST API references (index: `docs/api/README.md`) and a Bruno collection |
| `docs/event-contracts.md` | Topics, envelopes, payloads, retry and DLQ headers |
| `docs/testing-strategy.md`, `docs/failure-modes.md`, `docs/e2e-report.md` | How correctness is tested, the failure catalogue, the kept e2e run |
| `docs/benchmarks.md` | Measured load results with machine specs and caveats |
| `docs/runbook.md` | Diagnosing and resolving each alert |
| `docs/demo-script.md` | A guided demo |
| `docs/glossary.md` | Terms |
| `docs/interview/` | Interview preparation notes |
| `docs/blueprint.md`, `docs/BUILD_PLAN.md`, `docs/HANDOFF*.md`, `docs/STATE.md` | Requirements and design, the session plan, the handoff brief and audit, the current state |
