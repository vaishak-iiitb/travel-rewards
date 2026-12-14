# Travel Rewards & Booking Engine

A backend for a simulated travel credit card. Card spend earns reward coins, and coins plus money pay for flight bookings. It is built to stay correct under retries, duplicates, crashes and concurrency, and it proves that with tests that kill processes mid-flight and then check every invariant across three databases.

> **Everything is simulated.** There is no real card network, airline, GDS, payment gateway or personal data. The "payment gateway" is a simulator in this repository, card numbers are refused, and nothing here is a PCI-DSS or KYC claim.

## What it does

```mermaid
flowchart LR
    sim[spend-simulator] -->|card events| kafka[(Kafka)]
    kafka --> rewards[rewards-service<br/>ledger, wallet, rules, auth]
    user([client]) --> rewards
    user --> booking[booking-service<br/>search, holds, saga]
    booking -->|reserve / commit coins| rewards
    booking -->|authorize / capture| payment[payment-simulator]
    rewards --> rdb[(rewards_db)]
    booking --> bdb[(booking_db)]
    payment --> pdb[(payment_db)]
```

- **Earn:** card events arrive on Kafka at least once, possibly duplicated or out of order. They are applied exactly once in effect: dedupe and a state machine in one transaction, a config-driven rule engine with atomic monthly caps, coins in expiring lots, and an append-only double-entry ledger.
- **Book:** search is cached in Redis. `POST /api/bookings` is idempotent and answers 202. An orchestrated saga then runs, with its state in Postgres:
  1. hold seats;
  2. reserve coins;
  3. authorize the card;
  4. **issue the ticket** (the pivot);
  5. commit coins;
  6. capture payment.

  Before the pivot every step can be compensated; after it, steps retry until they succeed. A crash anywhere resumes from the database.
- **Operate:**
  - Prometheus metrics and Grafana dashboards, with alerts on stuck sagas, reconciliation mismatches and outbox lag;
  - JSON logs with correlation, user, saga and booking ids;
  - Redis rate limits (token bucket), booking velocity rules (a sliding-window log: at most 3 cards and Rs 5,00,000 on cards per user per 24 h; simulated risk controls), an Nginx edge, and a runbook.

Architecture with all diagrams: [docs/architecture.md](docs/architecture.md). Decisions: [docs/adr/](docs/adr/).

## The six invariants, and how they are checked
| Invariant | Enforced by | Proven by |
|---|---|---|
| No oversold seat | conditional decrement `WHERE seats_available >= n`; holds with expiry | 500 concurrent holds for 30 seats; expiry vs confirm x1000; e2e contention; checked after about 24k bookings under load |
| Ledger balanced and append-only | double-entry journals, idempotent by source; database triggers reject UPDATE and DELETE on journals and entries | balance tests; nightly reconciliation; e2e checker |
| Wallet = lots = ledger | wallet row lock, FEFO lots, cache updated in the same transaction | 200 parallel reserves on a balance for 50: exactly 50 succeed |
| Idempotency | dedupe table, business keys, `Idempotency-Key` with stored responses | duplicate and out-of-order event tests; concurrent same-key requests |
| Saga ends clean | DB-driven orchestrator, compensation by reference with tombstones | `kill -9` before and after every step; lost responses, 503 storms, declines; e2e cross-DB checker |
| Money is integer minor units | `long` paise everywhere, bps math that floors, `Math.multiplyExact` | `MoneyTest`; no floating point in any persisted path |

Each concurrency and invariant test was run once with its safeguard removed, to see it fail ("break-it" checks, recorded in the commit messages). See [docs/testing-strategy.md](docs/testing-strategy.md) and [docs/failure-modes.md](docs/failure-modes.md).

## Quick start
Requirements: JDK 21, Maven, Docker (Docker Desktop on macOS: `./scripts/setup-mac.sh`), plus `jq` and `curl` for the demos.
```bash
make up          # Postgres :5433, Redis :6379, Kafka :9092, Kafka UI http://localhost:8090
make keys        # local RS256 key pairs into ops/keys (gitignored)
make build       # the jars
make verify      # all tests (Testcontainers; needs Docker), as CI runs them

make run         # rewards :8081, booking :8082, payment :8083 in the background (logs in .run/)

./scripts/demo-booking.sh   # register, earn coins from card events, search, book (with a retry), watch the saga finish
make stop
```
A guided demo with chaos and `kill -9`: [docs/demo-script.md](docs/demo-script.md). APIs: [docs/api/README.md](docs/api/README.md) (OpenAPI at `/v3/api-docs`).

More targets: `make e2e` (fault-injection suite, about 3-4 min), `make obs-up` (Prometheus :9090, Grafana :3000), `make edge-up` (Nginx :8080), `make simulate ARGS=...`, `make replay-dlq`.

## Results (measured; see the caveats)
Measured on 2026-12-13 on an Apple M1 laptop with 8 GiB RAM. Services, databases, Kafka and the k6 load generator all ran on the same machine, which was swapping. Details, commands and caveats: [docs/benchmarks.md](docs/benchmarks.md).
- **Tests:** `mvn -B verify` runs 560 tests (2026-12-14). The e2e suite (21 scenarios with `kill -9`, SIGSTOP, payment chaos and a paused Kafka) passes, and a cross-database invariant check follows each scenario.
- **Search:** p95 2.5-3 ms up to 2,000 req/s. With the cache on, booking_db committed 765 transactions in a minute at 1,000 req/s; with it off, 59,792. Postgres CPU went from 14% to 1%.
- **Bookings:** up to 40 bookings/s, accept p95 31 ms and saga p95 178 ms (server-side). The saga path saturates between 40 and 60/s on this machine; past saturation, throughput degrades (see limitations).
- **Card events:** one rewards instance consumed 10,000 events in 30.5 s (328 events/s).
- **After about 24k bookings, many past saturation:** every confirmed booking had exactly one captured payment, and every coin booking a committed reservation. No orphan holds; the seat counters were exact on all 5,275 fare buckets.

## Non-goals
Real payments, cards, airlines or GDS. Multi-currency. A UI: the Flutter client was planned (ADR-27) but not built. Fare rules on cancellation: a confirmed booking can be cancelled for a full refund until departure (S27, docs/notes/cancellation.md), with no fees or partial cancellation. Multi-region, Kubernetes and real TLS (local Docker Compose only, ADR-31).

## Known limitations
- **Saga throughput past saturation:**
  - What happens: past about 40 bookings/s, sagas queue behind booking's 10-connection pool.
  - Measured: at 60 bookings/s offered, about 22 sagas/s completed with the old serial recovery runner and about 30-33/s with the parallel runner (4-8 workers). More workers raise the 202's p95, because they share the pool.
  - Next: size the connection pool, then measure again.
- **Delivery is at-least-once.** Exactly-once *effect* comes from idempotent consumers; `booking.events.v1` consumers must dedupe by `event_id`.
- **After the pivot, a saga can need a human:** if rewards or payment are down longer than a reservation (1 h) or an authorization (7 days) lives, the saga retries and is flagged by `booking.saga.stuck` ([docs/runbook.md](docs/runbook.md)).
- **Logout gap while Redis is down:** rewards and booking both check the logout denylist in Redis. If Redis is unreachable, both fail open, and a logged-out access token stays valid until it expires (at most 15 minutes). Refresh tokens are revoked durably in Postgres.
- **Rules:** rules load at startup (a change needs a restart), and they are judged by processing time, not by the event's timestamp.
- **Retention:** idempotency keys are kept 7 days. A retry after that gets 409 at booking, and is treated as a new request at the internal rewards and payment APIs, which are idempotent by state.
- **Payment simulator:** partial capture and refund are not supported. Webhooks are signed (HMAC-SHA256 with a timestamp) when `PAYMENT_WEBHOOK_SECRET` is set, but nothing in this repo receives them yet.
- **Rate limits:** they are fixed per rule, not adaptive load shedding.
- **Scans and CI:** the OWASP dependency scan and the CI k6 smoke job have not yet run on GitHub.
- **Untested:** soak results, virtual threads, and multiple instances per service.

The full list: [docs/STATE.md](docs/STATE.md#known-issues--todos).

## Repository and docs
- Layout: [docs/repo-structure.md](docs/repo-structure.md).
- How it was built: in numbered sessions ([docs/BUILD_PLAN.md](docs/BUILD_PLAN.md)), each with a design note in [docs/notes/](docs/notes/), with the status in [docs/HANDOFF_AUDIT.md](docs/HANDOFF_AUDIT.md).
- Terms: [docs/glossary.md](docs/glossary.md).
- Interview notes and project defense: [docs/interview/](docs/interview/README.md).

Stack: Java 21, Spring Boot 3.5 (web, security, JDBC with `JdbcClient`, no JPA), PostgreSQL 16 with Flyway, Kafka 3.9, Redis 7, Resilience4j, Micrometer and Prometheus, Testcontainers, ArchUnit, k6.
