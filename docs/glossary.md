# Glossary

Terms as this project uses them. Where a term has a wider industry meaning, the entry says how it applies here. Everything named here is simulated.

| Term | Meaning here |
|---|---|
| **ADR** | Architecture Decision Record: one decision, its alternatives and when they would win (`docs/adr/`) |
| **Advisory lock** | A Postgres lock on a number rather than a row (`pg_advisory_xact_lock`). Used to serialise card events for one transaction, reservations for one booking reference, and the outbox publisher's leader. Released at commit |
| **Aggregate** | The entity an event is about (`aggregate_type`, `aggregate_id` in the envelope), such as a card transaction or a coin wallet |
| **At-least-once** | Kafka and the outbox may deliver a message more than once, never zero times. Combined with idempotent consumers it gives an exactly-once *effect* |
| **Authorize / capture** | Card payment in two steps: authorization reserves the amount on the card, capture takes it. Void cancels an authorization; refund returns a capture. Simulated by payment-simulator |
| **Backoff with jitter** | Retry delays that grow exponentially and are randomised, so many clients do not retry in lockstep |
| **bps (basis points)** | One hundredth of a percent: 500 bps = 5%. Earn rates are stored in bps |
| **Bulkhead** | A cap on concurrent calls to one downstream service (Resilience4j, 10 by default), so a slow dependency cannot take every thread |
| **Cache-aside** | Read the cache, and on a miss load from the database and fill the cache. Used for flight search (45 s ± 15 s TTL) |
| **Circuit breaker** | Stops calling a failing dependency for a while (open), then probes (half-open), then resumes (closed) |
| **Clawback** | Taking back coins earned on a transaction that was refunded: min(requested, available), with the shortfall reported |
| **Clock injection** | Code reads time only from an injected `java.time.Clock`, so tests control time. Enforced by ArchUnit |
| **Coin** | The reward unit. 1 coin redeems for Rs 1 (100 paise). Whole numbers only |
| **Coin lot** | A batch of earned coins with its own `expires_at` and `remaining`. Lots are consumed FEFO |
| **Compensation** | The undo action for a saga step that happened (release a hold, release coins, void an authorization). Here it runs by reference and leaves tombstones |
| **Consumer dedupe** | `processed_messages(consumer, message_id)`, inserted in the same transaction as the effect, so a redelivered event changes nothing |
| **Coordinated omission** | A measurement error where a load generator waits for slow responses and so stops sending at the planned rate, hiding the stall. Avoided here with arrival-rate executors |
| **Correlation id** | `X-Correlation-Id`: one id that follows a request through logs, services and events |
| **DLQ** | Dead-letter queue (`card.transactions.dlq`): events that failed every retry or were invalid. Replayed with `make replay-dlq` |
| **Double-entry ledger** | Every movement is a journal of at least two entries whose debits equal its credits. Here it is append-only |
| **Exactly-once effect** | The outcome is applied once even though delivery is at-least-once, through dedupe and business keys. This project never claims exactly-once *delivery* |
| **Fare bucket** | A priced seat allotment on one flight: cabin, fare class (Q, M, Y, W, J), price and `seats_available` |
| **FEFO** | First-Expiring-First-Out: redemption takes coins from the lot that expires soonest |
| **Hold** | A temporary seat reservation with `expires_at` and a hard cap. Confirmed at the pivot, otherwise released or expired by the sweeper |
| **Idempotency key** | A client-chosen `Idempotency-Key` header. The first request's response is stored and replayed for retries with the same body |
| **Invariant** | A property that must always hold. The six here: inventory, ledger balanced and append-only, wallet, idempotency, the saga ends clean, money in integer minor units |
| **JWT (RS256)** | Signed tokens: rewards signs with its private key, and others verify with the public key only. User tokens last 15 min; refresh tokens rotate |
| **Keyset pagination** | Paging by "after this (created_at, id)" instead of OFFSET; stable and index-friendly. The cursor is opaque |
| **Lease** | The time a saga worker owns a claimed step. Past it, another worker may take over, so steps must be idempotent |
| **Little's Law** | L = λ × W: items in a system = arrival rate × time in the system. Used to size pools and read benchmarks |
| **MDC** | Mapped Diagnostic Context: per-thread log fields (`correlationId`, `userId`, `sagaId`, `bookingId`) |
| **Minor units / paise** | Money stored as an integer count of the smallest unit: 1 rupee = 100 paise |
| **NFR** | Non-functional requirement: the latency, throughput and correctness targets in blueprint 2.2 |
| **Open / closed model** | Load generation that starts requests on a schedule (open) or after previous ones finish (closed) |
| **Orchestrated saga** | One coordinator (booking-service) drives the steps of a cross-service transaction and their compensations, with its state in the database |
| **Outbox (transactional)** | Events are written to an `outbox` table in the same transaction as the change, then published to Kafka by a separate poller |
| **p95 / p99** | The latency that 95% / 99% of requests beat. Reported instead of averages |
| **Pivot step** | The saga step after which there is no going back: ISSUE_TICKET. Later steps retry until they succeed |
| **PNR** | Passenger Name Record locator: the 6-character booking reference (Crockford base32 here) |
| **Problem+json** | RFC 7807 error bodies: `type`, `title`, `status`, `detail`, plus `error_code` |
| **Reconciliation** | The nightly check that the wallet cache, the lots, the reservations and the ledger agree. It reports and never repairs |
| **Reservation (TCC)** | Try-Confirm-Cancel on coins: reserve (try), commit (confirm), release (cancel). It has a TTL, and expired reservations are swept |
| **Retry topic** | `card.transactions.retry.5s` / `.retry.1m`: delayed redelivery tiers before the DLQ |
| **Saga stuck** | `booking.saga.stuck`: unfinished sagas older than 15 minutes. Non-zero needs a human (docs/runbook.md) |
| **Service token** | A short-lived JWT that booking-service uses on rewards' `/internal/**`, with scope `rewards:reserve` |
| **SingleFlight** | Collapses concurrent cache misses for one key into one database load (per JVM) |
| **SKIP LOCKED** | `FOR UPDATE SKIP LOCKED`: concurrent workers take different rows instead of waiting. Used by the sweepers and the outbox publisher |
| **Tombstone** | A record that a reference was compensated (`released_booking_refs`, `voided_references`), so a late original request is refused rather than resurrecting the effect |
| **Token bucket** | The rate-limit algorithm: a bucket of capacity b refills at rate r, and a request takes one token |
| **UUIDv7** | Time-ordered UUIDs (`Ids.newId(clock)`): sortable, index-friendly, no shared sequence |
