# Travel Rewards & Booking Engine: Complete Build Blueprint

> A simulated travel-card platform: card spend → rewards coins → flight booking paid with coins + money, with correctness guaranteed under failure, retries, and concurrency.
>
> **How to read this document:** Sections 1-3 give you the *what* and *shape*. Section 4 is every design decision (ADRs) with alternatives and trade-offs. Sections 5-14 are the detailed design and file-by-file structure. Sections 15-18 are testing, load testing, milestones and failure modes. Section 19 tells you exactly what to learn and to what depth. Section 20 is interview Q&A. All diagrams are **Mermaid code** (see "Rendering diagrams" below).

---

## Table of Contents

1. [Project Overview](#1-project-overview)
2. [Requirements](#2-requirements)
3. [Architecture Overview (diagrams)](#3-architecture-overview)
4. [Design Decisions (ADRs)](#4-design-decisions-adrs)
5. [Domain Model & Database Design](#5-domain-model--database-design)
6. [Repository & Project Structure (every file)](#6-repository--project-structure)
7. [Rewards Service: Detailed Design](#7-rewards-service-detailed-design)
8. [Booking Service: Detailed Design](#8-booking-service-detailed-design)
9. [Payment Simulator Design](#9-payment-simulator-design)
10. [Messaging Design (Kafka, Outbox, Idempotency)](#10-messaging-design)
11. [API Design](#11-api-design)
12. [Cross-Cutting Concerns](#12-cross-cutting-concerns)
13. [Flutter App Design](#13-flutter-app-design)
14. [Infrastructure, Deployment, CI](#14-infrastructure-deployment-ci)
15. [Testing Strategy](#15-testing-strategy)
16. [Load Testing & Benchmarks](#16-load-testing--benchmarks)
17. [Build Order & Milestones](#17-build-order--milestones)
18. [Failure Mode Catalog](#18-failure-mode-catalog)
19. [What You Must Learn (topics and depth)](#19-what-you-must-learn)
20. [Interview Preparation](#20-interview-preparation)
21. [Resume, README and Honesty Guidelines](#21-resume-readme-and-honesty-guidelines)
22. [Glossary](#22-glossary)

### Rendering diagrams
All diagrams are Mermaid. Ways to render them:
- **GitHub / GitLab:** paste into any `.md` file inside a ```` ```mermaid ```` fence and it renders automatically.
- **Online editor:** https://mermaid.live (paste code, export PNG/SVG).
- **VS Code:** extension "Markdown Preview Mermaid Support".
- **CLI:** `npx @mermaid-js/mermaid-cli -i diagram.mmd -o diagram.svg`.
- **Notion / Obsidian / Docusaurus:** support Mermaid natively or via plugin.

---

## 1. Project Overview

### 1.1 One-paragraph pitch
A simulated travel-credit-card platform. A **spend simulator** emits card transaction events (authorization, clearing, reversal, refund). A **Rewards service** turns cleared spend into reward *coins* using configurable rules (category multipliers, monthly caps, expiry), stored in an immutable double-entry ledger. A **Booking service** lets users search flights, hold seats with a TTL, and pay with a mix of coins and money through an orchestrated **saga** that never double-books a seat and never loses or duplicates money, even when steps fail, time out, or are retried. A small **Payment Simulator** plays the role of an external gateway with injectable failures. A **Flutter app** is the client.

### 1.2 Why this project (what it demonstrates)
| Skill signal | Where it shows up |
|---|---|
| Java backend at depth | Two Spring Boot services, layered/hexagonal design |
| Data correctness | Double-entry ledger, integer money, DB constraints |
| Concurrency | Seat contention, wallet locking, parallel-request tests |
| Distributed systems | Saga, outbox, idempotent consumers, retries, DLQ |
| Event-driven design | Kafka topics, partition keys, ordering, redelivery |
| Production thinking | Metrics, tracing, load tests, failure injection, runbook |
| Frontend/mobile | Flutter client with real state management |
| Domain fit | Card lifecycle, rewards, expiry, flight inventory, payments |

### 1.3 Explicit non-goals (say these out loud in interviews)
- **No real money, real cards, real airlines.** Everything is simulated. Card networks, PCI-DSS, KYC, GST, and real GDS/airline APIs are out of scope. Never claim otherwise.
- **No Kubernetes, no multi-region, no service mesh.** Docker Compose only.
- **No seat-map selection (v1).** Inventory is by fare bucket (real airlines also manage inventory by booking class). Seat assignment is a stretch goal.
- **No microservice sprawl.** Three deployable Spring apps (two real, one fake external system) plus tools.

### 1.4 Scope tiers (so you always have something demoable)
| Tier | Scope | If you run out of time |
|---|---|---|
| **MVP (must ship)** | Rewards ledger + rule engine + idempotent Kafka consumer; booking with seat holds and a saga; payment simulator; failure-injection demo; k6 numbers | Never cut |
| **Core** | Outbox publisher, reservations (coin reserve/commit/release), coin expiry job, JWT auth, Flutter booking flow | Cut last |
| **Stretch** | Cancellation/refund saga, fraud/velocity checks, seat-level assignment, OpenTelemetry tracing, Debezium CDC variant, async command/reply saga transport | Cut first |

---

## 2. Requirements

### 2.1 Functional requirements

**Rewards service**
- FR-R1: Ingest card transaction events (`AUTHORIZED`, `CLEARED`, `REVERSED`, `REFUNDED`) from Kafka.
- FR-R2: Credit coins on `CLEARED` according to active rules; claw back coins on `REFUNDED`.
- FR-R3: Rules are data (not code): category multipliers, flat bonuses, per-period caps, priority and stacking, effective date ranges.
- FR-R4: Coins live in **lots** with an expiry (default 12 months); redemption consumes the earliest-expiring lots first (FEFO).
- FR-R5: Reserve / commit / release coins for a pending purchase (used by the Booking saga), with reservation TTL.
- FR-R6: Daily job expires coins whose lot has expired and posts ledger entries.
- FR-R7: Publish domain events (`CoinsCredited`, `CoinsClawedBack`, `CoinsExpired`).
- FR-R8: Users can view balance, expiring-soon coins, and statement (ledger view).
- FR-R9 (stretch): velocity/fraud rules that hold suspicious transactions from earning.

**Booking service**
- FR-B1: Search flights by origin, destination, date, passengers, cabin.
- FR-B2: Create a booking request with passengers, coins to use, and a payment method.
- FR-B3: Hold inventory with a TTL; expired holds are released automatically.
- FR-B4: Run the booking saga (hold → reserve coins → authorize payment → issue ticket → capture/commit) with compensation on failure.
- FR-B5: Expose booking status (`PENDING`, `CONFIRMED`, `FAILED`, `CANCELLED`) with a step-level timeline.
- FR-B6: Idempotent create-booking: retrying the same request never creates a second booking.
- FR-B7 (stretch): Cancel booking with refund of coins and money.

**Payment simulator**
- FR-P1: Authorize, capture, void, refund with idempotency keys.
- FR-P2: Configurable latency and failure injection (decline, 5xx, timeout-after-success, duplicate response).

**Client**
- FR-C1: Login, transaction feed, coin balance with expiring lots, flight search, booking flow, live booking status, booking history.

### 2.2 Non-functional requirements (targets to *measure*, not promise)
| Concern | Target |
|---|---|
| Correctness | **0 oversold seats**, **0 duplicate coin credits**, **0 lost coins** under redelivery, retries, crashes |
| Consistency | Ledger always balanced (sum debits = sum credits per journal); wallet cache == sum of lots == ledger liability (reconciliation job) |
| Availability of booking | Saga is resumable: kill any service mid-flow, on restart it completes or compensates |
| Throughput (laptop, Docker) | Aim for hundreds of spend events/sec and tens of bookings/sec; report what you *measure* |
| Latency | p95 booking-create (accept) < 300 ms; saga completion p95 < 3 s (with simulated latencies) |
| Durability | No acknowledged write lost (Postgres `fsync` on, Kafka `acks=all`) |
| Observability | Metrics for every saga step, consumer lag, outbox lag, hold expiry count |
| Security | JWT auth, authorization on every resource by owner, rate limiting, no secrets in repo |

### 2.3 Key invariants (the heart of your interview defense)
1. **Inventory invariant:** `seats_available >= 0` and `seats_available + sum(active holds) + sum(confirmed seats) = seats_total` for every fare bucket.
2. **Ledger invariant:** for every journal, `sum(debit) = sum(credit)`; ledger rows are never updated or deleted.
3. **Wallet invariant:** `wallet.available = sum(lot.remaining where not expired)`; `wallet.reserved = sum(active reservation amounts)`.
4. **Idempotency invariant:** applying the same message/request N times has the same effect as once.
5. **Saga invariant:** every saga terminates in `CONFIRMED` or `COMPENSATED/FAILED` with all side effects either completed or undone. No orphaned holds, reservations, or authorizations.
6. **Money invariant:** all money is integer minor units (paise); no floating point anywhere.

---

## 3. Architecture Overview

### 3.1 System context

```mermaid
flowchart LR
    U["User (Flutter app)"]
    SIM["Spend Simulator (tool)"]
    subgraph PLATFORM["Travel Rewards Platform"]
        RS["Rewards Service"]
        BS["Booking Service"]
    end
    PAY["Payment Simulator (fake external gateway)"]
    OBS["Observability Stack (Prometheus, Grafana, Tempo)"]

    U -->|"HTTPS REST + JWT"| RS
    U -->|"HTTPS REST + JWT"| BS
    SIM -->|"card transaction events (Kafka)"| RS
    BS -->|"reserve/commit/release coins (REST)"| RS
    BS -->|"authorize/capture/void (REST)"| PAY
    RS -.->|"metrics, traces"| OBS
    BS -.->|"metrics, traces"| OBS
```

### 3.2 Container diagram (what actually runs)

```mermaid
flowchart TB
    subgraph CLIENT["Client"]
        APP["Flutter App"]
    end

    subgraph EDGE["Edge (optional)"]
        NGINX["Nginx reverse proxy / rate limit"]
    end

    subgraph RSG["Rewards Service (Spring Boot)"]
        RAPI["REST API + Auth (JWT issuer)"]
        RCONS["Kafka Consumer: card.transactions"]
        RENG["Rule Engine + Ledger + Wallet"]
        RJOBS["Jobs: expiry, reservation sweeper, reconciliation"]
        ROUT["Outbox Publisher"]
    end

    subgraph BSG["Booking Service (Spring Boot)"]
        BAPI["REST API"]
        BSAGA["Saga Orchestrator"]
        BINV["Inventory + Hold Manager"]
        BJOBS["Jobs: hold expiry, saga recovery"]
        BOUT["Outbox Publisher"]
    end

    PSIM["Payment Simulator (Spring Boot)"]
    SPEND["Spend Simulator (Java CLI)"]

    KAFKA[("Kafka")]
    PGR[("Postgres: rewards_db")]
    PGB[("Postgres: booking_db")]
    PGP[("Postgres: payment_db")]
    REDIS[("Redis")]

    APP --> NGINX --> RAPI
    NGINX --> BAPI
    SPEND -->|"produce"| KAFKA
    KAFKA -->|"consume"| RCONS
    RCONS --> RENG
    RAPI --> RENG
    RENG --> PGR
    ROUT --> PGR
    ROUT -->|"produce rewards.events"| KAFKA
    RJOBS --> PGR

    BAPI --> BSAGA
    BSAGA --> BINV
    BINV --> PGB
    BSAGA --> PGB
    BOUT --> PGB
    BOUT -->|"produce booking.events"| KAFKA
    BJOBS --> PGB
    BSAGA -->|"REST + Idempotency-Key"| RAPI
    BSAGA -->|"REST + Idempotency-Key"| PSIM
    PSIM --> PGP

    RAPI --> REDIS
    BAPI --> REDIS
    RCONS --> REDIS
```

### 3.3 Deployment view (Docker Compose)

```mermaid
flowchart LR
    subgraph HOST["Docker Compose network: travel-net"]
        direction TB
        K["kafka (KRaft)"]
        KUI["kafka-ui"]
        R["redis"]
        P1["postgres-rewards"]
        P2["postgres-booking"]
        P3["postgres-payment"]
        S1["rewards-service :8081"]
        S2["booking-service :8082"]
        S3["payment-simulator :8083"]
        PR["prometheus :9090"]
        G["grafana :3000"]
        T["tempo / jaeger"]
    end
    S1 --- P1
    S2 --- P2
    S3 --- P3
    S1 --- K
    S2 --- K
    S1 --- R
    S2 --- R
    PR --> S1
    PR --> S2
    PR --> S3
    G --> PR
    S1 -.-> T
    S2 -.-> T
```

### 3.4 Service responsibilities (who owns what)

| Concern | Owner | Why |
|---|---|---|
| Users, login, JWT issuing | Rewards service | Cards and wallets are user-centric; avoids a 4th service |
| Cards, card transactions, rules | Rewards service | Same bounded context |
| Coin wallet, lots, ledger, reservations | Rewards service | Single owner of coin truth |
| Flights, fare buckets, holds | Booking service | Owns inventory truth |
| Bookings, passengers, tickets, sagas | Booking service | Owns booking truth |
| Payment authorizations/captures | Payment simulator | Stands in for an external system we *don't* control |

Each service owns its database. **No service reads another service's tables.** Cross-service data flows only through REST calls (commands/queries) or Kafka events.

---
## 4. Design Decisions (ADRs)

Each ADR: **Decision → Alternatives (pros/cons) → Why we chose it → Consequences → What an interviewer will ask.** Learn to argue *both* sides of every one of these. The strongest interview answer is never "I used X"; it is "I chose X over Y because of Z, and here is when Y would win."

---

### ADR-01: Service topology, two real services + one fake external system

**Decision:** `rewards-service` and `booking-service` are the real services; `payment-simulator` represents an external third party; `spend-simulator` is a tool.

| Alternative | Pros | Cons |
|---|---|---|
| **Modular monolith** | Simplest, real ACID transactions across rewards+booking, easiest to test | Cannot demonstrate saga/outbox/idempotent consumers, which are the point of the project |
| **2 services + external simulator (chosen)** | Real service boundary at a natural seam (coins vs inventory); distributed-transaction problems are *genuine*, not artificial | Operational overhead: two DBs, Kafka, inter-service auth |
| **6-10 microservices** (users, cards, rules, wallet, inventory, booking, notification...) | Looks "enterprise" | Microservice theater: shallow logic, huge overhead, hard to defend. Interviewers punish it |

**Why:** the boundary "who owns coin balances" vs "who owns seats" is a real seam where each side has strong invariants and different scaling profiles (spend events are high-volume/async; bookings are lower-volume/transactional). The saga is needed *because* the boundary exists.

**Consequences:** you must handle partial failure between services. That is the feature.

**Interview:** "Why not a monolith?" → "A monolith would be the right production choice at this scale. I split at a real ownership seam deliberately to demonstrate consistency across boundaries; I can explain how I'd merge them and what I'd lose."

---

### ADR-02: Language & framework, Java 21 + Spring Boot 3.x

| Alternative | Pros | Cons |
|---|---|---|
| **Java 21 + Spring Boot 3 (chosen)** | Matches Scapia's stated backend language; LTS; records, sealed types, pattern matching, virtual threads; huge ecosystem | Verbose; heavier startup |
| Kotlin + Spring | Concise | Not the target stack; extra thing to defend |
| Node/NestJS | Fast to build | Doesn't demonstrate the required Java skill |
| Go | Great for services | Same |

**Why:** the target role is Java backend. Use modern Java: `record` for DTOs/events/value objects, `sealed interface` for events and saga steps, `switch` pattern matching.

**Virtual threads (optional):** `spring.threads.virtual.enabled=true` is a one-line win for blocking JDBC/REST calls in the saga. Be ready to explain *why it helps* (blocking I/O no longer pins OS threads) and its caveats (pinning with `synchronized`, connection pool is still the bottleneck).

---

### ADR-03: Persistence access, Spring JDBC (`JdbcClient`) + Flyway vs JPA vs jOOQ

| Alternative | Pros | Cons |
|---|---|---|
| **JPA/Hibernate** | Industry default; less boilerplate for CRUD; interviewers ask about it | Hides SQL; `SELECT ... FOR UPDATE SKIP LOCKED`, conditional updates and locking are awkward; N+1 traps; dirty-checking magic conflicts with explicit concurrency control |
| **Spring `JdbcClient` / `JdbcTemplate` (chosen)** | Full control of SQL, locks, `RETURNING`, `ON CONFLICT`; transparent; forces you to know SQL | More boilerplate (row mappers); no automatic relationship mapping |
| **jOOQ** | Type-safe SQL, great DX | Code generation setup; license nuance for commercial DBs (fine for Postgres OSS); one more tool to explain |
| **MyBatis** | SQL in XML with mapping | Falls between the two; less common now |

**Why:** the correctness of this project *is* the SQL: `UPDATE ... WHERE available >= :n`, `INSERT ... ON CONFLICT DO NOTHING`, `FOR UPDATE SKIP LOCKED`. Explicit SQL is easier to reason about and to defend.

**Consequence:** you still must **learn JPA conceptually** (entities, lazy loading, N+1, `@Transactional` interplay, first-level cache) because most Spring interviews ask. Write a short note in `docs/adr/` on when you'd choose JPA instead.

---

### ADR-04: Database, PostgreSQL, one database per service

| Alternative | Pros | Cons |
|---|---|---|
| **Postgres, DB-per-service (chosen)** | Strong ACID, row locks, `SKIP LOCKED`, partial/unique indexes, `CHECK` constraints, JSONB, MVCC; boundary enforcement | Three Postgres containers |
| Shared database, shared schema | Easy joins, one container | Coupling; defeats the point; hidden cross-service transactions |
| MySQL | Fine RDBMS | Weaker constraint/index features for this design (partial indexes) |
| MongoDB/DynamoDB | Scale | Ledger and inventory need multi-row ACID & constraints |

**Consequence:** you can run one Postgres *instance* with three *databases* to save RAM. Still logically separate; say so in the README.

---

### ADR-05: Money & coin representation

**Decision:** `BIGINT` minor units (paise for INR). Coins are integer counts. A `Money(long minor, Currency currency)` value object in Java. **No `double`/`float`; avoid `BigDecimal` in persisted paths.**

| Alternative | Pros | Cons |
|---|---|---|
| **long minor units (chosen)** | Exact, fast, trivially indexable, no rounding surprises | Need explicit rounding when applying percentages; currency exponent handling (JPY has 0 decimals) |
| `BigDecimal` / `NUMERIC(19,4)` | Exact; arbitrary precision | Slower, verbose, scale/rounding bugs (`equals` vs `compareTo`) |
| `double` | Convenient | Wrong: `0.1 + 0.2 != 0.3`. Instant interview red flag |

**Rule application math:** rates are stored as **basis points** (bps; 500 bps = 5%). `coins = floor(amountPaise * bps / 1_000_000)` (paise → rupees is /100, bps → fraction is /10_000). Use `Math.multiplyExact` to fail loudly on overflow. Rounding policy = floor (never over-credit); document it.

**Coin value:** 1 coin = ₹1 at redemption (config constant). Coins are *not* money on the ledger; they are a separate liability unit with their own accounts.

---

### ADR-06: Coin bookkeeping, append-only double-entry ledger + cached wallet

| Alternative | Pros | Cons |
|---|---|---|
| **Double-entry append-only ledger + cached wallet row (chosen)** | Auditable, reconcilable, matches how fintech works; every coin movement has a cause; catches bugs via invariants | More tables, more code |
| Single `balance` column, mutated in place | Trivial | No history, can't audit, can't reconcile, lost-update bugs |
| Pure event sourcing (balance = fold of events) | Full history, replayable | Read cost, snapshotting, complexity, steep learning |
| Single-entry ledger (one row per movement, signed amount) | Simpler than double-entry | No balance-check invariant; can't detect one-sided posting bugs |

**Chosen model:**
- `ledger_accounts`: user coin accounts (`USER:{id}:COINS`, liability) + system accounts (`SYS:REWARDS_EXPENSE`, `SYS:REDEEMED`, `SYS:EXPIRED`, `SYS:CLAWBACK`).
- `ledger_journals`: one row per business event (idempotent by `(source_type, source_id)`).
- `ledger_entries`: ≥2 rows per journal, `direction` DEBIT/CREDIT, `amount > 0`. Invariant: per journal, sum(DEBIT) = sum(CREDIT).
- `coin_wallets`: cached `available` and `reserved` per user, updated **in the same transaction** as the ledger post.

**Posting patterns** (liability-account view: credit increases the user's coin balance):
| Event | Debit | Credit |
|---|---|---|
| Earn on clearing | `SYS:REWARDS_EXPENSE` | `USER:x:COINS` |
| Redeem for booking | `USER:x:COINS` | `SYS:REDEEMED` |
| Expiry | `USER:x:COINS` | `SYS:EXPIRED` |
| Clawback on refund | `USER:x:COINS` | `SYS:CLAWBACK` |
| Redemption refund | `SYS:REDEEMED` | `USER:x:COINS` |

**Reconciliation job (nightly):** for each user, `wallet.available + wallet.reserved == ledger balance of USER:x:COINS` and `wallet.available == sum(lots.remaining)`. Any mismatch raises a metric and a log line. Interviewers love this.

---

### ADR-07: Expiry, coin lots with FEFO consumption

| Alternative | Pros | Cons |
|---|---|---|
| **Lots (batches) with `expires_at`, consume First-Expiring-First-Out (chosen)** | Exact expiry, user-friendly ("500 coins expire on 12 Mar"), fair, testable | More rows; consumption logic |
| Single balance + periodic "expire everything older than N" | Simple | Can't know which coins expired; wrong when partial redemptions happen |
| FIFO by earn time | Simple | Same as FEFO only if all lots share the same TTL; FEFO is correct in general |

**Algorithm (redeem N coins):** lock wallet row → select unexpired lots `ORDER BY expires_at, id` → walk lots decrementing `remaining` until N satisfied → record `coin_lot_allocations` for reversibility. Complexity O(#lots touched).

---

### ADR-08: Concurrency control for wallets, pessimistic row lock on the wallet

| Alternative | Pros | Cons |
|---|---|---|
| **`SELECT ... FOR UPDATE` on the user's wallet row (chosen)** | Simple; serializes all mutations per user; no retries; consistent lock order avoids deadlock | Per-user throughput cap (fine: users are independent); lock held during the tx |
| Optimistic locking (`version` column + retry) | No held locks; good under low contention | Retry storms under contention; lot consumption spans many rows |
| `SERIALIZABLE` isolation | Correct by construction | Serialization failures need retry logic everywhere; perf cost |
| Postgres advisory locks (`pg_advisory_xact_lock(userHash)`) | No row needed | Hash collisions; invisible in schema; harder to reason about |
| Application-level `synchronized`/Redis lock | Familiar | Breaks with multiple instances or crashes; **not** durable/safe |

**Why:** contention exists only per user, so a per-user row lock is both simple and cheap. Locks are always acquired in the same order (wallet row first, then lots) so deadlocks cannot occur across coin operations.

**Test:** 200 parallel `reserve` calls on one wallet with balance for exactly 50 → exactly 50 succeed.

---

### ADR-09: Rules engine, small config-driven engine in your own code

| Alternative | Pros | Cons |
|---|---|---|
| **Custom engine: rules as rows (JSONB conditions), Java evaluator (chosen)** | Full control; easy to explain; testable; "new rules are config, not deploys" | You own the evaluator; limited expressiveness |
| Drools / rules engine | Powerful, declarative | Heavy, steep learning, hard to defend deeply |
| Spring Expression Language (SpEL) stored in DB | Flexible | Code-injection risk from stored expressions; hard to validate |
| Hard-coded `if/else` | Fastest | Defeats FR-R3 |

**Rule schema (stored in `reward_rules`):**
```json
{
  "id": "travel-5x", "version": 3, "priority": 100,
  "effective_from": "2026-01-01T00:00:00Z", "effective_to": null,
  "conditions": [
    {"field": "category", "op": "IN", "value": ["AIRLINE", "HOTEL"]},
    {"field": "amount_paise", "op": "GTE", "value": 10000}
  ],
  "action": {"type": "RATE_BPS", "value": 500},
  "cap": {"period": "MONTH", "max_coins": 2000},
  "stacking": "EXCLUSIVE"
}
```
**Evaluation:** load active rules (cached, refreshed on change) → filter by time window + conditions → resolve conflicts via `priority` and `stacking` (`EXCLUSIVE`: highest priority wins alone; `ADDITIVE`: all matching sum) → compute coins → apply each rule's cap using `reward_cap_usage` (atomic `UPDATE ... SET used = used + :n WHERE used + :n <= :max`, partial grant if near cap) → return an `EarnDecision` that lists *which rule produced how many coins* (stored for explainability).

**Patterns:** Strategy (`ConditionEvaluator` per operator), Specification, Chain of Responsibility (stacking resolution). Be ready to name them.

---

### ADR-10: Messaging backbone, Apache Kafka

| Alternative | Pros | Cons |
|---|---|---|
| **Kafka (KRaft mode) (chosen)** | Durable log, partitioned ordering, replay, consumer groups, industry standard for event-driven fintech; you can explain offsets/partitions deeply | Heavier to run; operational learning curve |
| RabbitMQ | Simple routing, per-message ack, easy | No replay/log semantics; ordering across consumers weaker; less "streaming" flavor |
| Redis Streams | Light, fast | Weaker durability guarantees by default; smaller ecosystem for this |
| AWS SQS/SNS | Managed | Cloud lock-in; not runnable locally without emulators |
| No broker (REST only) | Simplest | Loses decoupling, replay, backpressure |

**Why:** spend events are a natural high-volume ordered stream; replay lets you rebuild rewards from history; Kafka's semantics (at-least-once, partition ordering) force you to solve idempotency for real.

---

### ADR-11: Event format, JSON with a versioned envelope (vs Avro/Protobuf)

| Alternative | Pros | Cons |
|---|---|---|
| **JSON + explicit envelope + JSON Schema in `events-contract` (chosen)** | Human-readable in Kafka UI; zero extra infra; easy to debug | No compile-time enforcement across languages; larger payloads |
| Avro + Schema Registry | Compact; enforced compatibility rules | Extra container, tooling, learning |
| Protobuf | Compact, typed, great compat rules | Codegen setup |

**Envelope:**
```json
{
  "event_id": "018f...uuidv7",
  "event_type": "card.transaction.cleared",
  "event_version": 1,
  "occurred_at": "2026-10-03T10:15:30.123Z",
  "aggregate_type": "card_transaction",
  "aggregate_id": "txn_9f3a...",
  "correlation_id": "req_...",
  "causation_id": "evt_...",
  "producer": "spend-simulator",
  "payload": { }
}
```
**Compatibility rules (write in `docs/event-contracts.md`):** add fields only (optional); never rename/remove; bump `event_version` for breaking changes and dual-publish during migration. Consumers ignore unknown fields (`FAIL_ON_UNKNOWN_PROPERTIES=false`).

---

### ADR-12: Topics, partition keys, ordering

| Topic | Key | Partitions | Producer → Consumer |
|---|---|---|---|
| `card.transactions.v1` | `card_id` | 6 | spend-simulator → rewards |
| `rewards.events.v1` | `user_id` | 3 | rewards → (booking/notifications/analytics) |
| `booking.events.v1` | `booking_id` | 3 | booking → (rewards/analytics) |
| `*.retry.5s`, `*.retry.1m` | same as source | same | retry tiers |
| `*.dlq` | same as source | 1 | dead-letter |

**Why key by `card_id`:** all events for one transaction (`AUTHORIZED → CLEARED → REFUNDED`) share a card, so they land in one partition and are consumed **in order**. Ordering is only guaranteed *within* a partition; global ordering is not needed and would kill parallelism.

**Alternatives:** key by `txn_id` (also orders per transaction, better distribution, but loses per-card ordering that velocity checks need); key by `user_id` (aligns with wallet lock but hot users create hot partitions); no key (round-robin; breaks ordering — **wrong**).

**Partition count:** partitions cap consumer parallelism (`max consumers in group = partitions`). Six is enough for a laptop demo; explain that increasing partitions later changes key→partition mapping and can break ordering during the transition.

---

### ADR-13: Reliable event publishing, Transactional Outbox (polling publisher)

**Problem (dual-write):** "update DB, then publish to Kafka" can fail between the two, leaving state and events inconsistent.

| Alternative | Pros | Cons |
|---|---|---|
| Naive dual write (DB then Kafka) | Trivial | **Incorrect**: crash between → lost event; or publish-then-DB-fail → phantom event |
| **Outbox table + polling publisher (chosen)** | Atomic with business tx (same DB transaction); simple; no extra infra; at-least-once | Polling latency (~100-500 ms); publisher must be careful about ordering; table growth needs cleanup |
| Outbox + CDC (Debezium → Kafka Connect) | Low latency, no polling, preserves commit order | Extra infra (Connect, Debezium), config complexity. **Stretch goal variant** |
| Kafka transactions (exactly-once across DB and Kafka) | Elegant idea | Kafka transactions don't include your Postgres; cannot make DB+Kafka atomic |
| 2PC / XA | Textbook atomicity | Poor Kafka/Postgres support, blocking, availability cost |
| Listen-to-yourself pattern | Avoids dual write differently | Event consumed by own service; more moving parts |

**Publisher algorithm:**
```
loop every 200ms:
  BEGIN
    rows = SELECT * FROM outbox WHERE published_at IS NULL
           ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
    for r in rows: kafka.send(topic=r.topic, key=r.aggregate_id, value=r.payload).get()  -- sync ack
    UPDATE outbox SET published_at = now() WHERE id IN (...)
  COMMIT
```
**Guarantees:** at-least-once (a crash after send, before commit → resend). Consumers must be idempotent. **Ordering caveat:** with `SKIP LOCKED` and multiple publisher instances, two batches for the same aggregate may be sent out of order; mitigate by running a single publisher instance (leader via `pg_try_advisory_lock`) or partitioning outbox by aggregate hash. State this trade-off explicitly.

**Cleanup:** nightly `DELETE FROM outbox WHERE published_at < now() - interval '7 days'`.

---

### ADR-14: Consumer idempotency, retry, and DLQ

**Rule:** Kafka is at-least-once, so *every consumer must be idempotent*.

**Mechanism (chosen):** one DB transaction does: `INSERT INTO processed_messages(consumer, message_id) ON CONFLICT DO NOTHING` → if 0 rows inserted, skip; else apply business effects → commit → *then* ack the Kafka offset. Because dedupe insert and business effect commit atomically, a crash either does both or neither.

| Alternative | Pros | Cons |
|---|---|---|
| **`processed_messages` table in same tx (chosen)** | Exactly-once *effect*; simple; auditable | One extra insert per message; table cleanup |
| Natural idempotency only (unique constraint on `(txn_id, event_type)`) | No extra table | Only works when business keys exist; we do **both** (belt and braces) |
| In-memory/Redis dedupe cache | Fast | Lost on restart/eviction; not atomic with DB effects; **unsafe** |
| Kafka exactly-once (transactions) | Built-in | Only for Kafka→Kafka; doesn't cover DB side effects |

**Error handling ladder:**
1. **Transient** (DB deadlock, timeout): retry in-process with exponential backoff + jitter (3 attempts).
2. **Still failing / out-of-order:** publish to `card.transactions.retry.5s` then `.retry.1m` (non-blocking retry topics so one bad message doesn't block the partition).
3. **Poison / permanent** (schema invalid, unknown type, illegal state): publish to `.dlq` with headers (`error`, `stacktrace`, `original-topic`, `attempts`) and alert via metric. Provide a replay tool.

**Manual offset commit** (`enable.auto.commit=false`, `AckMode.MANUAL`): commit only after the DB transaction succeeds.

---

### ADR-15: Distributed transaction strategy, Orchestrated Saga

| Alternative | Pros | Cons |
|---|---|---|
| **Orchestrated saga (chosen)** | Explicit flow in one place; easy to persist state, observe, retry, test; failure paths are visible | Orchestrator is a central component; risk of "god class" |
| Choreographed saga (events only) | Loose coupling; no coordinator | Flow is implicit across services; hard to debug; cyclic dependency risk; awkward compensation ordering |
| 2PC / XA | Atomic | Blocking; unsupported by REST/Kafka; kills availability |
| TCC (Try-Confirm-Cancel) as the whole pattern | Strong isolation semantics | Every participant needs 3 endpoints. **We use TCC-style semantics for coins and payment** (reserve/commit/release, authorize/capture/void) *inside* an orchestrated saga |
| Do nothing (best effort) | Easy | Money bugs |

**Saga step taxonomy (state this in interviews):**
| Step | Type | Forward action | Compensation |
|---|---|---|---|
| S1 Create booking | compensable | insert `PENDING` | mark `FAILED` |
| S2 Hold inventory | compensable | conditional decrement + hold row | release hold |
| S3 Reserve coins (skipped if 0 coins) | compensable | rewards `POST /reservations` | `release` |
| S4 Authorize payment (skipped if 0 cash) | compensable | payment `authorize` | `void` |
| S5 Issue ticket | **pivot** | generate PNR/ticket rows | none: after this, saga must go *forward* |
| S6 Commit coins | **retriable** | rewards `commit` | n/a (retry until success) |
| S7 Capture payment | **retriable** | payment `capture` | n/a (retry until success) |
| S8 Mark `CONFIRMED` | retriable | update status; outbox event | n/a |

**Pivot logic:** everything before S5 can be undone cheaply; S5 is the point of no return (customer has a ticket); S6-S8 are idempotent operations retried until they succeed (with alerts if stuck). This is the design most interviewers want to hear.

**Saga persistence:** `saga_instances` (state, current step, attempt counters, next_retry_at, version) + `saga_step_log` (append-only history). The orchestrator is a **state machine driven from the DB**, not from in-memory stack frames, so a crash mid-saga is resumed by the recovery job.

---

### ADR-16: Saga step transport, synchronous REST with idempotency keys (vs async command/reply over Kafka)

| Alternative | Pros | Cons |
|---|---|---|
| **Sync REST + `Idempotency-Key` + persisted saga state + timeouts/retries (chosen)** | Simple to build, debug, and demo; latency is low; still fully correct given idempotency | Temporal coupling: participants must be up (mitigated by retries and recovery job) |
| Async commands/replies via Kafka | Fully decoupled; natural backpressure; robust to outages | Much more plumbing: reply topics, correlation, timeouts, more states. **Stretch goal** |
| gRPC | Typed, fast | New toolchain; overkill |

**Ambiguous outcomes:** a timeout tells you *nothing* about whether the remote executed. The saga therefore **always retries with the same idempotency key** (safe by design) and only compensates after retries are exhausted, in which case compensation itself uses idempotency keys (e.g., `void` on an authorization that may not exist returns success).

---

### ADR-17: Inventory model, fare-bucket counters (vs seat rows)

| Alternative | Pros | Cons |
|---|---|---|
| **Counter per (flight instance, cabin, fare class) (chosen)** | Matches airline RBD inventory; atomic conditional decrement; trivial to make race-free; fast | No specific seat numbers |
| One row per seat | Enables seat maps; row-level locks | Many rows; multi-seat atomicity requires locking N rows in order; more contention logic |
| Redis counters only | Very fast | Durability risk; source-of-truth ambiguity |

**Core atomic statement:**
```sql
UPDATE fare_buckets
   SET seats_available = seats_available - :n, version = version + 1
 WHERE id = :bucket_id AND seats_available >= :n
RETURNING seats_available;   -- 0 rows => sold out => fail fast, no lock wait beyond row lock
```
A `CHECK (seats_available >= 0)` constraint is the last line of defense. This statement is atomic under Postgres's default READ COMMITTED because the row lock plus re-evaluation of `WHERE` after lock acquisition ("EvalPlanQual") ensures two concurrent decrements don't both pass. Be able to explain this.

---

### ADR-18: Seat holds, DB rows with `expires_at` + sweeper (vs Redis TTL vs long transactions)

| Alternative | Pros | Cons |
|---|---|---|
| **`holds` table + counter decrement in one tx; `expires_at`; sweeper job with `SKIP LOCKED` (chosen)** | Single source of truth (Postgres); hold and counter change atomically; auditable; crash-safe | Sweeper latency (expiry lag of seconds); polling |
| Redis key with TTL as the hold | Native expiry; fast | Two systems can disagree (Redis says held, DB says available); TTL expiry events are unreliable/lossy; non-atomic with DB counter |
| Hold inside a long-lived DB transaction (lock rows while user pays) | Simple concept | **Never do this.** Holds connections and locks for seconds/minutes; kills the pool |
| Optimistic "no hold, check at pay time" | Simplest | Users pay then discover no seat; violates the requirement |

**Hold lifecycle:** `ACTIVE` → (`CONFIRMED` | `RELEASED` | `EXPIRED`). Sweeper: `UPDATE holds SET status='EXPIRED' WHERE id IN (SELECT id FROM holds WHERE status='ACTIVE' AND expires_at < now() FOR UPDATE SKIP LOCKED LIMIT 100) RETURNING ...` then increment `seats_available` for each. Both in one tx. Default hold TTL = 10 min; saga extends hold to at most a 15-min hard cap while payment is in-flight, so a hold cannot expire mid-payment (else oversell risk: state this reasoning).

**Race to design for:** hold expires *while* the saga is at S5. Rule: S5 first transitions the hold `ACTIVE → CONFIRMED` with `WHERE status='ACTIVE'`; if 0 rows updated, the hold was swept → saga compensates (void payment, release coins). This makes "expiry vs confirm" a single atomic decision in the DB.

---

### ADR-19: Payment modelling, authorize-then-capture via a separate simulator

| Alternative | Pros | Cons |
|---|---|---|
| **Auth then capture; separate simulator service (chosen)** | Compensation = cheap `void` (no money moved yet); models real card payments; simulator gives a genuine remote boundary for timeout/duplicate failure injection | Two calls; must handle auth expiry |
| Immediate charge; refund to compensate | One call | Compensation = refund (slower, money actually moved, fees, worse UX) |
| Mock inside booking service | Less code | No real network boundary; failure injection is fake; weaker demo |

**Simulator features:** idempotency keys per operation; state machine per payment (`AUTHORIZED → CAPTURED | VOIDED`, `CAPTURED → REFUNDED`); chaos knobs (fixed latency, random decline %, 5xx %, **"succeed but drop response"** to force timeout ambiguity, duplicate webhook).

---

### ADR-20: API idempotency, `Idempotency-Key` header + table

**Behavior (Stripe-style):**
1. Client sends `Idempotency-Key: <uuid>` on every mutating POST.
2. Server does `INSERT INTO idempotency_keys(key, user_id, request_hash, status='IN_PROGRESS') ON CONFLICT DO NOTHING`.
3. Inserted → process, then store `response_status`, `response_body`, `status='COMPLETED'`.
4. Conflict + `COMPLETED` + same request hash → **replay the stored response**.
5. Conflict + `IN_PROGRESS` → `409 Conflict` ("request in flight").
6. Conflict + *different* request hash → `422` ("key reused with different payload").

| Alternative | Pros | Cons |
|---|---|---|
| **Header + DB table (chosen)** | Durable; replays exact response; standard practice | Extra table; TTL cleanup (24-72h) |
| Natural unique keys (e.g., client-generated booking id) | Simple | Not general; response replay not covered |
| Redis with TTL | Fast | Not atomic with DB write; may evict; risk of double-processing |

---

### ADR-21: Authentication, JWT (RS256) issued by rewards-service, validated locally by others

| Alternative | Pros | Cons |
|---|---|---|
| **JWT RS256, short-lived access (15 min) + refresh token (chosen)** | Stateless validation via public key; no shared session store; standard | Revocation is hard until expiry (mitigate: short TTL, refresh-token rotation + denylist in Redis) |
| Session cookies + Redis | Easy revocation | Needs shared store; awkward for mobile |
| OAuth2 with Keycloak | Real-world IdP | Big extra container, config rabbit hole |
| HS256 shared secret | Simple | Every service can *mint* tokens; poor practice across services |
| API keys | Simple | Not user-scoped |

**Service-to-service:** booking → rewards uses a **service JWT** (`sub=booking-service`, `scope=rewards:reserve`) signed by a separate service key; rewards' internal endpoints require it. State plainly that production would use mTLS/workload identity.

**Passwords:** Argon2id or bcrypt (cost ≥ 10) via Spring Security `PasswordEncoder`.

---

### ADR-22: Rate limiting & velocity, Redis

| Alternative | Pros | Cons |
|---|---|---|
| **Redis token bucket (Bucket4j or Lua script) for API; Redis sliding-window counters for spend velocity (chosen)** | Shared across instances; atomic via Lua; O(1) | Redis is a dependency; failure mode must be chosen (fail-open for API, fail-closed for fraud → decide and document) |
| In-memory per instance | No dependency | Wrong with N instances |
| Postgres counters | Durable | Slow for hot paths |
| Nginx `limit_req` only | Zero code | Coarse; not per-user/business-aware (we still use it at the edge) |

**Algorithms to know:** fixed window (burst at boundary), sliding window log/counter, token bucket (chosen for API), leaky bucket.

---

### ADR-23: Resilience, timeouts, retries, circuit breaker (Resilience4j)

- **Timeouts everywhere** (connect 500 ms, read 2 s for REST calls). A missing timeout is a latent outage.
- **Retries** only for idempotent calls, with exponential backoff **and jitter** (avoid thundering herd), max 3 in-line; the saga's persisted `next_retry_at` handles longer retry horizons.
- **Circuit breaker** around payment-simulator and rewards calls (open at 50% failure over 20 calls; half-open probe after 10 s). Explain states CLOSED/OPEN/HALF_OPEN.
- **Bulkhead:** separate small thread/connection pools per downstream so a slow payment gateway can't starve rewards calls.
- **Backpressure:** bounded queues; `429`/`503` with `Retry-After` when overloaded.

| Alternative | Note |
|---|---|
| Spring Retry only | No circuit breaker/bulkhead |
| Hystrix | Deprecated |
| Hand-rolled | Bug-prone; use the library, understand the theory |

---

### ADR-24: Observability, Micrometer + Prometheus + Grafana + structured logs (+ OpenTelemetry tracing stretch)

- **Metrics (Micrometer → Prometheus):** RED per endpoint (Rate, Errors, Duration histogram), saga step duration and outcome counters, outbox lag (`now - oldest unpublished`), consumer lag, hold sweep count, DLQ count, wallet-lock wait time, reconciliation mismatches.
- **Logging:** JSON logs (Logback + logstash encoder), MDC fields `correlationId`, `sagaId`, `bookingId`, `userId`. Never log PII/secrets.
- **Tracing:** OpenTelemetry Java agent → Tempo/Jaeger; propagate `traceparent` through HTTP and Kafka headers. Stretch, but a strong signal.
- **Dashboards:** one Grafana board per service + one "Business & Saga" board.

Alternatives: ELK/Loki (logs), Datadog/NewRelic (paid), Actuator only (no time series). Chosen stack is free and local.

---

### ADR-25: Testing, Testcontainers-first integration tests

| Layer | Tool | Why |
|---|---|---|
| Unit | JUnit 5, AssertJ, Mockito | Pure logic (rule engine, Money, saga state machine transitions) |
| Integration | **Testcontainers** (Postgres, Kafka, Redis) | Real SQL locking, real constraints, real Kafka semantics; H2 hides Postgres-specific behavior |
| Concurrency | `ExecutorService` + `CountDownLatch`/`CyclicBarrier` | Prove no oversell/no double-spend |
| Contract | Event JSON-schema tests; Spring Cloud Contract or Pact (optional) | Detect breaking event changes |
| Failure injection | Payment simulator chaos knobs + Testcontainers Toxiproxy (optional) | Prove compensations |
| Property-based | jqwik (optional) | Ledger balance invariants over random operation sequences |
| Architecture | ArchUnit | Enforce layer rules (domain must not import Spring/JDBC) |
| Load | k6 | Numbers for the resume |

**Never use H2 for this project.** `FOR UPDATE SKIP LOCKED`, partial indexes and Postgres isolation semantics are the point.

---

### ADR-26: Search & caching

- **Search source:** flights are pre-seeded `flight_schedules` expanded into `flight_instances` for the next 90 days by a seeder. Search is a plain indexed SQL query `(origin, destination, departure_date)` joined to fare buckets.
- **Cache:** Redis cache-aside for search results, TTL 30-60 s, key `search:{o}:{d}:{date}:{cabin}`. Availability shown may be slightly stale; **the hold is the authority**. Say this: "search is eventually consistent, booking is strongly consistent."
- **Alternatives:** Elasticsearch (overkill), no cache (fine at low load; but shows you know when to cache), CDN (n/a).
- **Cache pitfalls to know:** stampede (use short random TTL jitter or single-flight), stale reads, invalidation (we choose TTL-only, not event invalidation, for simplicity).

---

### ADR-27: Flutter client, Riverpod + go_router + Dio + freezed

| Concern | Chosen | Alternatives (why not) |
|---|---|---|
| State management | **Riverpod** (`AsyncNotifier`) | Provider (older), Bloc (more boilerplate; fine and common in industry), GetX (discouraged), setState (doesn't scale) |
| Navigation | **go_router** | Navigator 1.0 (imperative), auto_route (codegen) |
| HTTP | **Dio** with interceptors (auth, retry, idempotency-key injection) | `http` package (no interceptors) |
| Models | **freezed + json_serializable** | Manual (error-prone), built_value |
| Storage | `flutter_secure_storage` for tokens | SharedPreferences (not secure) |
| Live status | Polling every 1-2 s w/ backoff, or SSE | WebSockets (overkill) |

Bloc is very common in Indian product companies; if you have time, know Bloc's concepts even though you use Riverpod (see §19).

---

### ADR-28: Repo & build layout, monorepo, Maven multi-module

| Alternative | Pros | Cons |
|---|---|---|
| **Monorepo + Maven multi-module (chosen)** | One clone; shared `events-contract`; atomic cross-service changes; Maven is ubiquitous in Java shops | Larger repo; build coupling |
| Gradle (Kotlin DSL) | Faster, flexible | Different from many enterprise stacks; more DSL to learn |
| Polyrepo | Independence | Painful for a solo project |

**Shared libraries:** `events-contract` (event DTOs + JSON schemas) and `platform-commons` (Money, outbox, idempotency, error model, correlation filter). Shared libraries between services are contentious (coupling). Justification: they hold *cross-cutting infrastructure*, not domain logic; domain code is never shared. Be able to argue the opposite (duplicate to keep services independent).

---

### ADR-29: Schema migration, Flyway

Versioned SQL migrations `V001__init.sql`, one Flyway history table per DB. Alternatives: Liquibase (XML/YAML, rollbacks), manual scripts (drift), Hibernate `ddl-auto` (**never** in anything serious). Rule: migrations are immutable after merge; roll forward with a new file. Index creation on large tables uses `CREATE INDEX CONCURRENTLY` (know why: avoids write lock; can't run inside a transaction).

---

### ADR-30: Time & IDs

- **Time:** store `timestamptz` (UTC). Inject `java.time.Clock` into every component that reads "now" so tests can control time (expiry, TTL, caps). Never call `Instant.now()` directly in domain logic.
- **IDs:** **UUIDv7** (time-ordered) for primary keys. Alternatives: `bigserial` (predictable, leaks volume, hard across services), UUIDv4 (random → index fragmentation/insert cost), ULID (similar to v7, not a standard UUID type). Booking references shown to humans use a separate 6-char PNR (Crockford base32).

---

### ADR-31: Infrastructure, Docker Compose only

Alternatives: Kubernetes (huge overhead; not needed to prove the skills), bare-metal scripts (non-reproducible). Compose gives one-command reproducibility: `make up`. Mention (don't build) what K8s would add: readiness/liveness probes (you *do* expose `/actuator/health/{readiness,liveness}`), HPA, rolling deploys.

---

### Summary table of decisions

| # | Decision | Chosen | Main rejected alternative |
|---|---|---|---|
| 01 | Topology | 2 services + fake external | Monolith / 10 microservices |
| 02 | Stack | Java 21 + Spring Boot 3 | Kotlin/Node/Go |
| 03 | DB access | JdbcClient + Flyway | JPA / jOOQ |
| 04 | Datastore | Postgres, DB per service | Shared DB / NoSQL |
| 05 | Money | long minor units | double / BigDecimal |
| 06 | Coins | Double-entry ledger + wallet cache | Balance column / event sourcing |
| 07 | Expiry | FEFO lots | Age-based bulk expiry |
| 08 | Wallet concurrency | Pessimistic row lock | Optimistic / SERIALIZABLE |
| 09 | Rules | Custom config-driven | Drools / SpEL |
| 10 | Broker | Kafka | RabbitMQ / SQS |
| 11 | Event format | JSON envelope | Avro/Protobuf |
| 12 | Keys | card_id / user_id / booking_id | No key |
| 13 | Publishing | Outbox polling | Dual write / CDC / 2PC |
| 14 | Consumers | Dedupe table in same tx + retry topics + DLQ | Cache dedupe |
| 15 | Distributed tx | Orchestrated saga w/ pivot | Choreography / 2PC |
| 16 | Saga transport | Sync REST + idempotency | Async command/reply |
| 17 | Inventory | Fare-bucket counters | Seat rows |
| 18 | Holds | DB rows + sweeper | Redis TTL |
| 19 | Payment | Auth/capture, separate simulator | Immediate charge |
| 20 | API idempotency | Header + table | Redis / natural keys |
| 21 | Auth | JWT RS256 | Sessions / Keycloak |
| 22 | Rate limit | Redis token bucket | In-memory |
| 23 | Resilience | Resilience4j | Hand-rolled |
| 24 | Observability | Micrometer/Prometheus/Grafana | ELK/Datadog |
| 25 | Testing | Testcontainers | H2 |
| 26 | Search | SQL + Redis cache-aside | Elasticsearch |
| 27 | Flutter | Riverpod/go_router/Dio | Bloc/Provider |
| 28 | Repo | Maven monorepo | Gradle/polyrepo |
| 29 | Migrations | Flyway | Liquibase/ddl-auto |
| 30 | Time/IDs | UTC + Clock + UUIDv7 | bigserial/UUIDv4 |
| 31 | Infra | Docker Compose | Kubernetes |

---
## 5. Domain Model & Database Design

### 5.1 Rewards service: class diagram (domain layer)

```mermaid
classDiagram
    class Money {
        <<value object>>
        +long minor
        +String currency
        +plus(Money) Money
        +minus(Money) Money
        +percentBps(int bps) long
    }
    class CardTransaction {
        +UUID id
        +String externalTxnId
        +UUID cardId
        +UUID userId
        +String merchantName
        +String mcc
        +Category category
        +Money amount
        +TxnStatus status
        +apply(TxnEvent) TransitionResult
    }
    class TxnStatus {
        <<enumeration>>
        AUTHORIZED
        CLEARED
        REVERSED
        REFUNDED
        DECLINED
    }
    class RewardRule {
        +String ruleId
        +int version
        +int priority
        +Stacking stacking
        +Interval effective
        +List~Condition~ conditions
        +RewardAction action
        +Cap cap
        +matches(TxnContext) boolean
    }
    class Condition {
        <<interface>>
        +test(TxnContext) boolean
    }
    class RewardAction {
        <<sealed interface>>
    }
    class RateBps
    class FlatCoins
    class EarnDecision {
        +long totalCoins
        +List~RuleContribution~ contributions
    }
    class RuleEngine {
        +evaluate(TxnContext, Instant) EarnDecision
    }
    class Wallet {
        +UUID userId
        +long available
        +long reserved
        +long version
    }
    class CoinLot {
        +UUID id
        +UUID userId
        +long original
        +long remaining
        +Instant earnedAt
        +Instant expiresAt
    }
    class CoinReservation {
        +UUID id
        +UUID userId
        +String bookingRef
        +long amount
        +ReservationStatus status
        +Instant expiresAt
    }
    class Journal {
        +UUID id
        +String sourceType
        +String sourceId
        +List~Entry~ entries
        +assertBalanced()
    }
    class Entry {
        +UUID accountId
        +Direction direction
        +long amount
    }
    class LedgerService {
        +post(Journal)
    }
    class WalletService {
        +credit(userId, coins, expiresAt, source)
        +reserve(userId, coins, bookingRef)
        +commit(reservationId)
        +release(reservationId)
        +expireDueLots()
    }

    CardTransaction --> TxnStatus
    CardTransaction --> Money
    RuleEngine --> RewardRule
    RewardRule o-- Condition
    RewardRule --> RewardAction
    RewardAction <|-- RateBps
    RewardAction <|-- FlatCoins
    RuleEngine --> EarnDecision
    WalletService --> Wallet
    WalletService --> CoinLot
    WalletService --> CoinReservation
    WalletService --> LedgerService
    LedgerService --> Journal
    Journal *-- Entry
```

### 5.2 Booking service: class diagram (domain layer)

```mermaid
classDiagram
    class FlightInstance {
        +UUID id
        +String flightNo
        +String origin
        +String destination
        +Instant departure
        +Instant arrival
        +List~FareBucket~ buckets
    }
    class FareBucket {
        +UUID id
        +Cabin cabin
        +String fareClass
        +long priceMinor
        +int seatsTotal
        +int seatsAvailable
        +int version
        +tryReserve(int n) boolean
    }
    class Hold {
        +UUID id
        +UUID bucketId
        +UUID bookingId
        +int quantity
        +HoldStatus status
        +Instant expiresAt
        +confirm()
        +release()
        +expire()
    }
    class Booking {
        +UUID id
        +String pnr
        +UUID userId
        +BookingStatus status
        +long totalMinor
        +long coinsUsed
        +long cashMinor
        +List~Passenger~ passengers
    }
    class Passenger {
        +String firstName
        +String lastName
        +LocalDate dob
        +String gender
    }
    class Ticket {
        +String ticketNo
        +UUID passengerId
        +Instant issuedAt
    }
    class SagaInstance {
        +UUID id
        +UUID bookingId
        +SagaState state
        +int attempt
        +Instant nextRetryAt
        +long version
        +advance() SagaAction
    }
    class SagaStep {
        <<interface>>
        +execute(SagaContext) StepResult
        +compensate(SagaContext) StepResult
        +kind() StepKind
    }
    class HoldInventoryStep
    class ReserveCoinsStep
    class AuthorizePaymentStep
    class IssueTicketStep
    class CommitCoinsStep
    class CapturePaymentStep
    class SagaOrchestrator {
        +start(Booking)
        +resume(SagaInstance)
        +compensate(SagaInstance)
    }
    class RewardsClient {
        <<port>>
        +reserve()
        +commit()
        +release()
    }
    class PaymentClient {
        <<port>>
        +authorize()
        +capture()
        +void_()
    }

    FlightInstance "1" *-- "many" FareBucket
    FareBucket "1" <-- "many" Hold
    Booking "1" *-- "many" Passenger
    Booking "1" *-- "many" Ticket
    Booking "1" -- "1" SagaInstance
    SagaOrchestrator --> SagaInstance
    SagaOrchestrator --> SagaStep
    SagaStep <|.. HoldInventoryStep
    SagaStep <|.. ReserveCoinsStep
    SagaStep <|.. AuthorizePaymentStep
    SagaStep <|.. IssueTicketStep
    SagaStep <|.. CommitCoinsStep
    SagaStep <|.. CapturePaymentStep
    ReserveCoinsStep --> RewardsClient
    CommitCoinsStep --> RewardsClient
    AuthorizePaymentStep --> PaymentClient
    CapturePaymentStep --> PaymentClient
```

### 5.3 Rewards DB: ER diagram

```mermaid
erDiagram
    USERS ||--o{ CARDS : owns
    USERS ||--|| COIN_WALLETS : has
    USERS ||--o{ CARD_TRANSACTIONS : makes
    CARDS ||--o{ CARD_TRANSACTIONS : used_in
    CARD_TRANSACTIONS ||--o{ CARD_TRANSACTION_EVENTS : history
    CARD_TRANSACTIONS ||--o{ EARN_DECISIONS : produces
    REWARD_RULES ||--o{ EARN_DECISIONS : applied_in
    USERS ||--o{ COIN_LOTS : holds
    COIN_LOTS ||--o{ COIN_LOT_ALLOCATIONS : consumed_by
    COIN_RESERVATIONS ||--o{ COIN_LOT_ALLOCATIONS : allocates
    USERS ||--o{ COIN_RESERVATIONS : requests
    LEDGER_JOURNALS ||--|{ LEDGER_ENTRIES : contains
    LEDGER_ACCOUNTS ||--o{ LEDGER_ENTRIES : posted_to
    USERS ||--o{ REWARD_CAP_USAGE : tracked_by
    REWARD_RULES ||--o{ REWARD_CAP_USAGE : limits

    USERS {
        uuid id PK
        string email UK
        string password_hash
        string status
        timestamptz created_at
    }
    CARDS {
        uuid id PK
        uuid user_id FK
        string last4
        string network
        string status
    }
    CARD_TRANSACTIONS {
        uuid id PK
        string external_txn_id UK
        uuid card_id FK
        uuid user_id FK
        string mcc
        string category
        bigint amount_paise
        string currency
        string status
        timestamptz authorized_at
        timestamptz cleared_at
    }
    CARD_TRANSACTION_EVENTS {
        uuid id PK
        uuid card_transaction_id FK
        string event_type
        uuid message_id UK
        timestamptz occurred_at
    }
    REWARD_RULES {
        string rule_id PK
        int version PK
        int priority
        jsonb conditions
        jsonb action
        jsonb cap
        string stacking
        timestamptz effective_from
        timestamptz effective_to
    }
    EARN_DECISIONS {
        uuid id PK
        uuid card_transaction_id FK
        string rule_id
        int rule_version
        bigint coins
        uuid journal_id FK
    }
    COIN_WALLETS {
        uuid user_id PK
        bigint available
        bigint reserved
        bigint version
    }
    COIN_LOTS {
        uuid id PK
        uuid user_id FK
        bigint original
        bigint remaining
        timestamptz earned_at
        timestamptz expires_at
        uuid source_journal_id FK
    }
    COIN_RESERVATIONS {
        uuid id PK
        uuid user_id FK
        string booking_ref UK
        bigint amount
        string status
        timestamptz expires_at
    }
    COIN_LOT_ALLOCATIONS {
        uuid reservation_id FK
        uuid lot_id FK
        bigint amount
    }
    LEDGER_ACCOUNTS {
        uuid id PK
        string code UK
        string type
        uuid user_id
    }
    LEDGER_JOURNALS {
        uuid id PK
        string source_type
        string source_id
        timestamptz created_at
    }
    LEDGER_ENTRIES {
        bigint id PK
        uuid journal_id FK
        uuid account_id FK
        string direction
        bigint amount
    }
    REWARD_CAP_USAGE {
        uuid user_id PK
        string rule_id PK
        string period_key PK
        bigint used
    }
```

### 5.4 Booking DB: ER diagram

```mermaid
erDiagram
    AIRPORTS ||--o{ FLIGHT_SCHEDULES : origin
    FLIGHT_SCHEDULES ||--o{ FLIGHT_INSTANCES : expands_to
    FLIGHT_INSTANCES ||--|{ FARE_BUCKETS : sells
    FARE_BUCKETS ||--o{ HOLDS : reserved_by
    BOOKINGS ||--o{ HOLDS : requests
    BOOKINGS ||--|{ PASSENGERS : includes
    BOOKINGS ||--o{ TICKETS : issues
    BOOKINGS ||--|| SAGA_INSTANCES : driven_by
    SAGA_INSTANCES ||--o{ SAGA_STEP_LOG : records
    BOOKINGS ||--o{ PAYMENT_ATTEMPTS : pays

    FLIGHT_INSTANCES {
        uuid id PK
        string flight_no
        string origin
        string destination
        timestamptz departure_at
        timestamptz arrival_at
        string status
    }
    FARE_BUCKETS {
        uuid id PK
        uuid flight_instance_id FK
        string cabin
        string fare_class
        bigint price_paise
        int seats_total
        int seats_available
        int version
    }
    HOLDS {
        uuid id PK
        uuid fare_bucket_id FK
        uuid booking_id FK
        int quantity
        string status
        timestamptz expires_at
    }
    BOOKINGS {
        uuid id PK
        string pnr UK
        uuid user_id
        string status
        bigint total_paise
        bigint coins_used
        bigint cash_paise
        string idempotency_key
        timestamptz created_at
    }
    PASSENGERS {
        uuid id PK
        uuid booking_id FK
        string first_name
        string last_name
        date dob
    }
    TICKETS {
        uuid id PK
        uuid booking_id FK
        uuid passenger_id FK
        string ticket_no UK
        timestamptz issued_at
    }
    SAGA_INSTANCES {
        uuid id PK
        uuid booking_id FK
        string state
        int attempt
        timestamptz next_retry_at
        bigint version
        jsonb context
    }
    SAGA_STEP_LOG {
        bigint id PK
        uuid saga_id FK
        string step
        string direction
        string outcome
        string detail
        timestamptz at
    }
    PAYMENT_ATTEMPTS {
        uuid id PK
        uuid booking_id FK
        string payment_ref
        string operation
        string status
        string idempotency_key
    }
```

### 5.5 Core DDL: Rewards service (`V001__init.sql`, abridged but structurally complete)

```sql
CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE users (
  id UUID PRIMARY KEY,
  email TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','BLOCKED')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE cards (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id),
  last4 CHAR(4) NOT NULL,
  network TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'ACTIVE'
);
CREATE INDEX idx_cards_user ON cards(user_id);

CREATE TABLE card_transactions (
  id UUID PRIMARY KEY,
  external_txn_id TEXT NOT NULL UNIQUE,          -- idempotency at the business level
  card_id UUID NOT NULL REFERENCES cards(id),
  user_id UUID NOT NULL REFERENCES users(id),
  merchant_name TEXT NOT NULL,
  mcc CHAR(4) NOT NULL,
  category TEXT NOT NULL,
  amount_paise BIGINT NOT NULL CHECK (amount_paise > 0),
  currency CHAR(3) NOT NULL DEFAULT 'INR',
  status TEXT NOT NULL CHECK (status IN ('AUTHORIZED','CLEARED','REVERSED','REFUNDED','DECLINED')),
  authorized_at TIMESTAMPTZ,
  cleared_at TIMESTAMPTZ,
  version BIGINT NOT NULL DEFAULT 0
);
CREATE INDEX idx_txn_user_time ON card_transactions(user_id, authorized_at DESC);

CREATE TABLE card_transaction_events (
  id UUID PRIMARY KEY,
  card_transaction_id UUID NOT NULL REFERENCES card_transactions(id),
  event_type TEXT NOT NULL,
  message_id UUID NOT NULL UNIQUE,               -- Kafka event_id; dedupe
  occurred_at TIMESTAMPTZ NOT NULL,
  payload JSONB NOT NULL
);

CREATE TABLE reward_rules (
  rule_id TEXT NOT NULL,
  version INT NOT NULL,
  priority INT NOT NULL,
  stacking TEXT NOT NULL CHECK (stacking IN ('EXCLUSIVE','ADDITIVE')),
  conditions JSONB NOT NULL,
  action JSONB NOT NULL,
  cap JSONB,
  effective_from TIMESTAMPTZ NOT NULL,
  effective_to TIMESTAMPTZ,
  active BOOLEAN NOT NULL DEFAULT TRUE,
  PRIMARY KEY (rule_id, version)
);

CREATE TABLE coin_wallets (
  user_id UUID PRIMARY KEY REFERENCES users(id),
  available BIGINT NOT NULL DEFAULT 0 CHECK (available >= 0),
  reserved  BIGINT NOT NULL DEFAULT 0 CHECK (reserved  >= 0),
  version BIGINT NOT NULL DEFAULT 0,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE coin_lots (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id),
  original BIGINT NOT NULL CHECK (original > 0),
  remaining BIGINT NOT NULL CHECK (remaining >= 0 AND remaining <= original),
  earned_at TIMESTAMPTZ NOT NULL,
  expires_at TIMESTAMPTZ NOT NULL,
  source_journal_id UUID NOT NULL
);
-- The FEFO query and expiry sweeper both use this partial index:
CREATE INDEX idx_lots_fefo ON coin_lots(user_id, expires_at, id) WHERE remaining > 0;
CREATE INDEX idx_lots_expiry ON coin_lots(expires_at) WHERE remaining > 0;

CREATE TABLE coin_reservations (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id),
  booking_ref TEXT NOT NULL UNIQUE,              -- idempotency: one reservation per booking
  amount BIGINT NOT NULL CHECK (amount > 0),
  status TEXT NOT NULL CHECK (status IN ('RESERVED','COMMITTED','RELEASED','EXPIRED')),
  expires_at TIMESTAMPTZ NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_res_expiry ON coin_reservations(expires_at) WHERE status = 'RESERVED';

CREATE TABLE coin_lot_allocations (
  reservation_id UUID NOT NULL REFERENCES coin_reservations(id),
  lot_id UUID NOT NULL REFERENCES coin_lots(id),
  amount BIGINT NOT NULL CHECK (amount > 0),
  PRIMARY KEY (reservation_id, lot_id)
);

CREATE TABLE ledger_accounts (
  id UUID PRIMARY KEY,
  code TEXT NOT NULL UNIQUE,                     -- e.g. USER:<uuid>:COINS, SYS:REWARDS_EXPENSE
  type TEXT NOT NULL CHECK (type IN ('LIABILITY','EXPENSE','REVENUE','CONTRA')),
  user_id UUID
);

CREATE TABLE ledger_journals (
  id UUID PRIMARY KEY,
  source_type TEXT NOT NULL,                     -- EARN, REDEEM, EXPIRE, CLAWBACK, REDEEM_REFUND
  source_id TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (source_type, source_id)                -- idempotent posting
);

CREATE TABLE ledger_entries (
  id BIGSERIAL PRIMARY KEY,
  journal_id UUID NOT NULL REFERENCES ledger_journals(id),
  account_id UUID NOT NULL REFERENCES ledger_accounts(id),
  direction TEXT NOT NULL CHECK (direction IN ('DEBIT','CREDIT')),
  amount BIGINT NOT NULL CHECK (amount > 0)
);
CREATE INDEX idx_entries_journal ON ledger_entries(journal_id);
CREATE INDEX idx_entries_account ON ledger_entries(account_id);

-- Append-only enforcement: block UPDATE/DELETE on ledger tables
CREATE OR REPLACE FUNCTION forbid_mutation() RETURNS trigger AS $$
BEGIN RAISE EXCEPTION 'ledger is append-only'; END; $$ LANGUAGE plpgsql;
CREATE TRIGGER trg_entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER trg_journals_immutable BEFORE UPDATE OR DELETE ON ledger_journals
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();

-- Optional: deferred constraint trigger asserting each journal balances at COMMIT
-- (belt-and-braces to the application-level Journal.assertBalanced()).

CREATE TABLE earn_decisions (
  id UUID PRIMARY KEY,
  card_transaction_id UUID NOT NULL REFERENCES card_transactions(id),
  rule_id TEXT NOT NULL, rule_version INT NOT NULL,
  coins BIGINT NOT NULL CHECK (coins >= 0),
  journal_id UUID REFERENCES ledger_journals(id)
);

CREATE TABLE reward_cap_usage (
  user_id UUID NOT NULL,
  rule_id TEXT NOT NULL,
  period_key TEXT NOT NULL,                      -- e.g. '2026-10'
  used BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, rule_id, period_key)
);

-- Cross-cutting tables (from platform-commons)
CREATE TABLE outbox (
  id BIGSERIAL PRIMARY KEY,
  event_id UUID NOT NULL UNIQUE,
  topic TEXT NOT NULL,
  aggregate_type TEXT NOT NULL,
  aggregate_id TEXT NOT NULL,                    -- used as Kafka key
  payload JSONB NOT NULL,
  headers JSONB NOT NULL DEFAULT '{}',
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  published_at TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox(id) WHERE published_at IS NULL;

CREATE TABLE processed_messages (
  consumer TEXT NOT NULL,
  message_id UUID NOT NULL,
  processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, message_id)
);

CREATE TABLE idempotency_keys (
  idem_key TEXT NOT NULL,
  scope TEXT NOT NULL,                           -- user id or service principal
  request_hash TEXT NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('IN_PROGRESS','COMPLETED')),
  response_status INT,
  response_body JSONB,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (scope, idem_key)
);
```

### 5.6 Core DDL: Booking service (`V001__init.sql`)

```sql
CREATE TABLE flight_schedules (
  id UUID PRIMARY KEY,
  flight_no TEXT NOT NULL,
  origin CHAR(3) NOT NULL, destination CHAR(3) NOT NULL,
  dep_time TIME NOT NULL, duration_min INT NOT NULL,
  days_of_week INT NOT NULL                       -- bitmask
);

CREATE TABLE flight_instances (
  id UUID PRIMARY KEY,
  schedule_id UUID NOT NULL REFERENCES flight_schedules(id),
  flight_no TEXT NOT NULL,
  origin CHAR(3) NOT NULL, destination CHAR(3) NOT NULL,
  departure_at TIMESTAMPTZ NOT NULL, arrival_at TIMESTAMPTZ NOT NULL,
  status TEXT NOT NULL DEFAULT 'SCHEDULED',
  UNIQUE (schedule_id, departure_at)
);
CREATE INDEX idx_flights_search ON flight_instances(origin, destination, departure_at);

CREATE TABLE fare_buckets (
  id UUID PRIMARY KEY,
  flight_instance_id UUID NOT NULL REFERENCES flight_instances(id),
  cabin TEXT NOT NULL CHECK (cabin IN ('ECONOMY','PREMIUM_ECONOMY','BUSINESS')),
  fare_class CHAR(1) NOT NULL,
  price_paise BIGINT NOT NULL CHECK (price_paise > 0),
  seats_total INT NOT NULL CHECK (seats_total >= 0),
  seats_available INT NOT NULL CHECK (seats_available >= 0 AND seats_available <= seats_total),
  version INT NOT NULL DEFAULT 0,
  UNIQUE (flight_instance_id, cabin, fare_class)
);

CREATE TABLE bookings (
  id UUID PRIMARY KEY,
  pnr CHAR(6) UNIQUE,                             -- assigned at ticketing
  user_id UUID NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('PENDING','CONFIRMED','FAILED','CANCELLED')),
  fare_bucket_id UUID NOT NULL REFERENCES fare_buckets(id),
  passenger_count INT NOT NULL CHECK (passenger_count BETWEEN 1 AND 9),
  total_paise BIGINT NOT NULL,
  coins_used BIGINT NOT NULL DEFAULT 0,
  cash_paise BIGINT NOT NULL,
  failure_reason TEXT,
  idempotency_key TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (user_id, idempotency_key),
  CHECK (total_paise = cash_paise + coins_used * 100)   -- 1 coin = Rs 1 = 100 paise
);

CREATE TABLE holds (
  id UUID PRIMARY KEY,
  fare_bucket_id UUID NOT NULL REFERENCES fare_buckets(id),
  booking_id UUID NOT NULL REFERENCES bookings(id) UNIQUE,   -- one hold per booking
  quantity INT NOT NULL CHECK (quantity > 0),
  status TEXT NOT NULL CHECK (status IN ('ACTIVE','CONFIRMED','RELEASED','EXPIRED')),
  expires_at TIMESTAMPTZ NOT NULL,
  hard_expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_holds_expiry ON holds(expires_at) WHERE status = 'ACTIVE';

CREATE TABLE passengers (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL REFERENCES bookings(id),
  first_name TEXT NOT NULL, last_name TEXT NOT NULL,
  dob DATE NOT NULL, gender TEXT NOT NULL
);

CREATE TABLE tickets (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL REFERENCES bookings(id),
  passenger_id UUID NOT NULL REFERENCES passengers(id),
  ticket_no TEXT NOT NULL UNIQUE,
  issued_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (booking_id, passenger_id)               -- ticketing idempotency
);

CREATE TABLE saga_instances (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL UNIQUE REFERENCES bookings(id),
  state TEXT NOT NULL,          -- see SagaState enum in section 8.3
  attempt INT NOT NULL DEFAULT 0,
  next_retry_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  version BIGINT NOT NULL DEFAULT 0,
  context JSONB NOT NULL,       -- reservation id, payment ref, etc.
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_saga_due ON saga_instances(next_retry_at)
  WHERE state NOT IN ('CONFIRMED','COMPENSATED','FAILED');

CREATE TABLE saga_step_log (
  id BIGSERIAL PRIMARY KEY,
  saga_id UUID NOT NULL REFERENCES saga_instances(id),
  step TEXT NOT NULL,
  direction TEXT NOT NULL CHECK (direction IN ('FORWARD','COMPENSATE')),
  outcome TEXT NOT NULL,        -- STARTED, SUCCEEDED, FAILED, TIMEOUT
  detail TEXT,
  at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE payment_attempts (
  id UUID PRIMARY KEY,
  booking_id UUID NOT NULL REFERENCES bookings(id),
  operation TEXT NOT NULL CHECK (operation IN ('AUTHORIZE','CAPTURE','VOID','REFUND')),
  idempotency_key TEXT NOT NULL UNIQUE,
  payment_ref TEXT,
  status TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- plus outbox, processed_messages, idempotency_keys (same shape as rewards)
```

### 5.7 Index and constraint rationale (know why each exists)
| Index/constraint | Purpose |
|---|---|
| `UNIQUE(external_txn_id)` | Business-level idempotency of transactions |
| `UNIQUE(consumer, message_id)` | Message-level dedupe |
| `UNIQUE(source_type, source_id)` on journals | A journal can be posted at most once |
| Partial index `idx_lots_fefo ... WHERE remaining > 0` | Small, hot index for FEFO; exhausted lots don't bloat it |
| Partial index `idx_holds_expiry ... WHERE status='ACTIVE'` | Sweeper scans only live holds |
| Partial index `idx_outbox_unpublished` | Publisher scans only unpublished rows |
| `CHECK(seats_available >= 0)` | Last-line oversell defense |
| `UNIQUE(booking_id)` on holds | Prevents double-hold on saga retry |
| `UNIQUE(booking_id, passenger_id)` on tickets | Idempotent ticket issuing |
| `CHECK(total = cash + coins*100)` | Payment split integrity |
| Ledger triggers | Enforce append-only at the DB level |

---
