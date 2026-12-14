# Architecture

What is built, as diagrams. Everything is simulated: card networks, airlines and payments are stand-ins written for this project, and no real money or card data is involved. The decisions behind each part are in `docs/adr/`, and the reasoning in `docs/notes/`.

## 1. Context

```mermaid
flowchart LR
    user([Traveller<br/>curl / scripts / k6])
    sim[spend-simulator<br/>CLI: seeded card events]
    subgraph platform[Travel Rewards platform]
        rewards[rewards-service :8081<br/>auth, ledger, wallet, rules]
        booking[booking-service :8082<br/>search, holds, saga]
        payment[payment-simulator :8083<br/>simulated card gateway]
    end
    kafka[(Kafka)]
    edge[Nginx edge :8080<br/>optional]

    user -->|HTTPS in production, HTTP locally| edge
    edge --> rewards
    edge --> booking
    user -.->|direct in dev| rewards
    user -.-> booking
    sim -->|card.transactions.v1| kafka
    kafka --> rewards
    booking -->|REST + service JWT + Idempotency-Key| rewards
    booking -->|REST + API key + Idempotency-Key| payment
    rewards -->|rewards.events.v1 via outbox| kafka
    booking -->|booking.events.v1 via outbox| kafka
```

## 2. Containers and data

```mermaid
flowchart TB
    subgraph pg[(PostgreSQL 16: one instance, three databases)]
        rdb[(rewards_db)]
        bdb[(booking_db)]
        pdb[(payment_db)]
    end
    redis[(Redis 7)]
    kafka[(Kafka 3.9 KRaft)]

    rewards[rewards-service] --> rdb
    rewards -->|access-token denylist, rate limits| redis
    booking[booking-service] --> bdb
    booking -->|search cache, rate limits, velocity, denylist reads| redis
    payment[payment-simulator] --> pdb
    rewards <--> kafka
    booking --> kafka
    prom[Prometheus + Grafana<br/>make obs-up] -.->|scrape /actuator/prometheus| rewards
    prom -.-> booking
    prom -.-> payment
```

Each service owns its database through its own Flyway migrations, and no service reads another's tables (ADR-04). Libraries shared at build time: `platform-commons` (money, ids, errors, outbox, idempotency, JWT, rate limiting) and `events-contract` (envelope, payloads, JSON Schemas).

## 3. Earning coins (card spend -> coins)

```mermaid
sequenceDiagram
    autonumber
    participant S as spend-simulator
    participant K as Kafka card.transactions.v1
    participant C as rewards consumer
    participant DB as rewards_db
    participant O as outbox publisher
    participant R as Kafka rewards.events.v1

    S->>K: AUTHORIZED, CLEARED / REVERSED, REFUNDED (key = card_id)
    K->>C: poll (at-least-once)
    C->>C: validate JSON Schema
    rect rgb(235, 245, 255)
    note over C,DB: ONE transaction
    C->>DB: processed_messages.tryInsert(event_id): a duplicate stops here
    C->>DB: advisory lock(external txn id), then load the transaction FOR UPDATE
    C->>C: TxnTransitions.decide(state, event): pure
    C->>DB: on CLEARED: rules -> EarnDecision, caps, lot, balanced journal, wallet
    C->>DB: on REFUNDED: clawback (min(requested, available)), journal
    C->>DB: outbox row (coins credited / clawed back)
    end
    C-->>K: commit offset
    Note over C,K: transient error -> retry.5s -> retry.1m -> DLQ (make replay-dlq)
    O->>DB: claim unpublished rows (SKIP LOCKED)
    O->>R: send (key = user_id), mark published
```

### Card transaction state machine (`TxnTransitions`, pure)

```mermaid
stateDiagram-v2
    [*] --> AUTHORIZED: AUTHORIZED
    AUTHORIZED --> CLEARED: CLEARED (earn coins)
    AUTHORIZED --> REVERSED: REVERSED
    CLEARED --> REFUNDED: REFUNDED (claw back)
    note right of AUTHORIZED
      first event not AUTHORIZED: OUT_OF_ORDER (retried)
      same event again: DUPLICATE (no effect)
      anything else: ILLEGAL (logged, no effect)
    end note
```

## 4. Booking a flight (the saga)

`POST /api/bookings` validates the request and, in one transaction, writes:
- the booking (PENDING), the passengers and the first `saga_instances` row;
- the stored idempotent response.

It returns **202**. The saga then runs from the database: a kick-off thread starts it at once, and a recovery runner every 1 s resumes anything due. Each step is claimed (version plus lease), run **outside** any transaction, then recorded with a version guard. A crash at any point leaves a row that is due again.

```mermaid
sequenceDiagram
    autonumber
    participant U as Client
    participant B as booking-service
    participant BDB as booking_db
    participant R as rewards-service
    participant P as payment-simulator

    U->>B: POST /api/bookings (Idempotency-Key)
    B->>R: GET /api/wallet (advisory pre-check, outside the tx)
    B->>BDB: booking + passengers + saga row + stored 202 (one tx)
    B-->>U: 202 Accepted, Location: /api/bookings/{id}
    B->>BDB: S1 HOLD_INVENTORY: conditional decrement, hold with expires_at
    B->>R: S2 RESERVE_COINS (booking_ref = booking id, TTL)
    B->>BDB: extend the hold (up to its hard cap)
    B->>P: S3 AUTHORIZE_PAYMENT (merchant_ref = booking id)
    B->>BDB: S4 ISSUE_TICKET, the PIVOT: confirm hold + PNR + tickets (one tx)
    B->>R: S5 COMMIT_COINS (retried until it succeeds)
    B->>P: S6 CAPTURE_PAYMENT (retried until it succeeds)
    B->>BDB: CONFIRMED + booking.confirmed outbox row (same tx)
    U->>B: GET /api/bookings/{id}: status, PNR, step timeline
```

### Saga states (`SagaTransitions`, pure; 29-row table test)

```mermaid
stateDiagram-v2
    direction LR
    [*] --> HOLD_INVENTORY
    HOLD_INVENTORY --> RESERVE_COINS: done
    RESERVE_COINS --> AUTHORIZE_PAYMENT: done / skipped (no coins)
    AUTHORIZE_PAYMENT --> ISSUE_TICKET: done / skipped (no cash)
    ISSUE_TICKET --> COMMIT_COINS: done (pivot passed)
    COMMIT_COINS --> CAPTURE_PAYMENT: done
    CAPTURE_PAYMENT --> CONFIRMED: done
    CONFIRMED --> [*]

    HOLD_INVENTORY --> COMPENSATED: failed (sold out)
    HOLD_INVENTORY --> UNDO_HOLD: exhausted
    RESERVE_COINS --> UNDO_HOLD: failed
    AUTHORIZE_PAYMENT --> UNDO_COINS: failed (declined)
    RESERVE_COINS --> UNDO_COINS: exhausted (may have happened)
    AUTHORIZE_PAYMENT --> UNDO_PAYMENT: exhausted
    UNDO_PAYMENT --> UNDO_COINS: voided by reference
    UNDO_COINS --> UNDO_HOLD: released by reference
    UNDO_HOLD --> COMPENSATED: released
    COMPENSATED --> [*]
```

The diagram labels each forward state by the step that runs next. The `saga_instances.state` column stores the last milestone reached instead: `STARTED` (HOLD_INVENTORY next), `INVENTORY_HELD`, `COINS_RESERVED`, `PAYMENT_AUTHORIZED`, `TICKETED` (the pivot passed), `COINS_COMMITTED` and `CONFIRMED`. The `UNDO_*` boxes are the `COMPENSATING_PAYMENT`, `COMPENSATING_COINS` and `COMPENSATING_INVENTORY` states.
- **Before the pivot:**
  - "failed" means the step definitely had no effect, so the steps before it are undone.
  - "exhausted" means its retries ran out with the outcome unknown, so it is undone too.
- **Compensations:** they run by reference (`booking_ref` and `merchant_ref` are the booking id). They leave tombstones, so a late original request cannot resurrect what was undone. They are retried until they succeed.
- **After the pivot:** there is no going back. COMMIT_COINS and CAPTURE_PAYMENT retry without limit, and a saga stuck there is counted by `booking.saga.stuck` and handled by the runbook.

### Seat inventory

```mermaid
flowchart LR
    fb[fare_buckets<br/>seats_available] -->|UPDATE ... WHERE seats_available >= n| hold[holds ACTIVE<br/>expires_at, hard_expires_at]
    hold -->|pivot| conf[holds CONFIRMED]
    hold -->|compensation or sweeper<br/>SKIP LOCKED| rel[RELEASED / EXPIRED<br/>seats returned]
```

The invariant, checked by tests, by the e2e checker and after the S26 load run: for every fare bucket, `seats_total - seats_available` equals the sum of its ACTIVE and CONFIRMED holds, and `seats_available` never goes below 0.

## 5. Reliability building blocks

| Problem | Mechanism | Where |
|---|---|---|
| A database change and its event must both happen or neither | Transactional outbox; a polling publisher with an advisory-lock leader and `SKIP LOCKED` | `platform-commons` outbox, ADR-13 |
| Kafka redelivers | `processed_messages` dedupe in the same transaction, plus business keys (`external_txn_id`, journal `(source_type, source_id)`) | ADR-14 |
| Clients retry POSTs | `Idempotency-Key`: key, effect and stored response in one transaction | `IdempotentExecutor`, ADR-20 |
| Remote calls fail or hang | Timeouts, retry with jitter, circuit breaker, bulkhead; Ok / Rejected / Unavailable (maybe executed) | `ResilientHttp`, ADR-23 |
| A worker dies mid-saga | Claim with version and lease; state in the database; 1 s recovery runner | ADR-15 |
| A compensation races the original call | Compensation by reference, with tombstones | rewards V006, payment V002 |
| Money or coins drift | Balanced journals, wallet cache updated in the same transaction, nightly reconciliation | ADR-06 |
| Abuse and floods | Redis token bucket per rule (login fails closed), Nginx `limit_req` at the edge | ADR-22 |

## 6. Where to look next
- **API:** docs/api/README.md.
- **Events:** docs/event-contracts.md.
- **Failures and recovery:** docs/failure-modes.md and docs/runbook.md.
- **Measured performance:** docs/benchmarks.md.
- **Repository layout:** docs/repo-structure.md.
