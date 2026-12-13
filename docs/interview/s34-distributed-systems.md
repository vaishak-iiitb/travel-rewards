# S34: Distributed systems, Kafka and messaging

This note uses the same eight parts as S33:
1. Plain explanation.
2. Internals.
3. How this project uses it, with files.
4. Alternatives.
5. Pitfalls.
6. Five questions with model answers.
7. Snippet.
8. Three gotchas.

File paths are relative to `com.travelrewards.<module>`. Everything external is **simulated**: there is no card network, no airline or GDS, and no real gateway. The engineering problems they create are real ones: retries, duplicates, partial failure and concurrency. Numbers come only from `docs/benchmarks.md`.

---

## 1. Kafka

**1. Plain.** Kafka is a distributed, append-only log, split into **partitions**. Producers append records, and consumers read them at their own pace and remember an **offset**. Order is guaranteed only within one partition, so records that must stay in order share a **key**.

**2. Internals.**
- **Partitions and replicas.** A topic has N partitions, and each partition has a leader and followers. The followers that keep up form the **ISR** (in-sync replicas). With `acks=all`, the leader acknowledges a write only after every member of the ISR has it. `min.insync.replicas` sets the floor for durability.
- **Idempotent producer.** `enable.idempotence=true` gives the producer an id and gives each record a sequence number per partition. The broker then drops a duplicate that comes from the producer's own retry. That is **transport** dedupe only: it does nothing about the application sending the same business event twice.
- **Consumer groups.** Each partition is assigned to at most one consumer in a group. A rebalance moves partitions when members join, leave or time out (`max.poll.interval.ms`). Committed offsets live in `__consumer_offsets`.
- **Delivery.** If you commit after processing, you get **at least once**. If you commit before, you get at most once. Kafka transactions (a transactional producer plus `read_committed`) give exactly-once only for read-process-write that stays **inside Kafka**.
- **KRaft** replaces ZooKeeper with a Raft quorum of controllers. The dev stack runs `apache/kafka` in KRaft mode.

**3. In this project.**
- **Topics** (`events-contract/.../cardtxn/CardTransactionTopics`):
  - `card.transactions.v1` has 6 partitions and is keyed by `card_id`, so one card's events stay in order (ADR-12; the key is set in `spend/KafkaEventPublisher`).
  - The retry topics `.retry.5s` and `.retry.1m` have the same number of partitions. `.dlq` has 1.
  - `rewards.events.v1` and `booking.events.v1` are keyed by aggregate id (`booking/jobs/KafkaOutboxSender`). Nothing consumes them yet; they are the integration surface.
- **Producers** use `acks: all` and `enable.idempotence: true` (rewards and booking `application.yml`).
- **Consumer** (`rewards/messaging/CardTransactionListener`):
  - `ack-mode: manual`, with the offset acknowledged only after the DB transaction commits;
  - `isolation.level: read_committed`;
  - `max-poll-records: 100`;
  - concurrency 3 on the main topic.
- **Retry ladder** (`RetryRouting`, `FailureRouter`, `RetryHeaders`):
  - a retryable failure goes to 5s, then to 1m, then to the DLQ after `maxRetryAttempts`;
  - a non-retryable failure goes straight to the DLQ;
  - each retry tier has its own listener container. It waits for `x-not-before` with `nack(Duration)`, not `Thread.sleep`.
- **DLQ replay** (`DlqReplayer`) takes a snapshot of the end offsets and replays only up to them, so a record that fails again cannot loop forever.

**4. Alternatives.**
- **RabbitMQ or SQS.** Per-message acks and routing, with no replayable log. They win for task queues.
- **Pulsar.** Tiered storage and per-message acks on top of a log.
- **Postgres as a queue (`SKIP LOCKED`).** Wins at low volume when you want a single dependency. This project already uses it for its *internal* work queues: saga rows, holds and the outbox.
- **Spring `@RetryableTopic`.** Wins when retries are triggered purely by exceptions. Here OUT_OF_ORDER is a *result*, not an exception, and ADR-12 fixes the topic names.

**5. Pitfalls.**
- **Hot partitions.** One card with huge volume pins one partition.
- **Changing the partition count.** It remaps keys and breaks per-key order for in-flight data.
- **Slow processing.** Processing that takes longer than `max.poll.interval.ms` triggers a rebalance, and the batch is redelivered.
- **Auto-commit with asynchronous work.** It loses messages.
- **Blocking retries on the main partition.** They stall every key behind the bad record.
- **Mistaking producer idempotence for application idempotence.**

**6. Questions.**
- *How do you keep order for one card and still scale?* Key by `card_id`. Order is per partition, and parallelism is the number of partitions, which is 6 here. Retry topics can reorder events, so the transaction state machine (`txn/TxnTransitions`) has to tolerate that: OUT_OF_ORDER, for example a refund that arrives before its authorization, goes to a retry topic instead of being applied.
- *What happens if the consumer crashes after the DB commit but before the ack?* Kafka redelivers the record. The first statement in the handler's DB transaction is `ProcessedMessageRepository.tryInsert(consumer, event_id)` (`txn/CardTransactionEventHandler`), which hits the unique key and becomes a no-op. The effect therefore happens once, even though the message was delivered twice.
- *Why not Kafka transactions?* They only make Kafka→Kafka atomic. Our effect is a Postgres write, so the atomic unit is a DB transaction containing the dedupe row, the effect and the outbox row.
- *What goes to the DLQ, and then what?* Poison records (schema-invalid, non-retryable) and records whose retries ran out. They keep their headers (reason, attempts). `make replay-dlq` re-feeds a snapshot once the cause is fixed.
- *How would you size the partitions?* Target throughput divided by per-consumer throughput, plus headroom, because adding partitions later breaks key order. I measured the consumer path only through the spend benchmark: 10,000 events in 30.53 s, about 328 events/s, on one laptop (`docs/benchmarks.md`). That is not a partition-sizing study.

**7. Snippet** (the ack ordering in the listener):
```java
processor.process(record);   // one DB tx: dedupe row + effect + outbox row
ack.acknowledge();           // only after commit; a crash in between = redelivery = no-op
```

**8. Gotchas.**
- `read_committed` hides aborted transactional writes. It does not make *your* consumer exactly-once.
- A retry topic is still at-least-once, so the consumer must dedupe on `event_id` there as well.
- Static Testcontainers Kafka is shared across tests, so assert "my messages are present", never exact counts.

---

## 2. Delivery semantics and idempotent consumers

**1. Plain.** Networks lose acknowledgements, so a sender has to retry. Retrying means the receiver can see duplicates. You can't get exactly-once *delivery*, but you can get an exactly-once **effect** by making the receiver idempotent.

**2. Internals.** The Two Generals problem means no finite exchange of messages over a lossy channel can make both sides certain. In practice, delivery is at-least-once and every receiver deduplicates. A dedupe key must be:
- **stable**, chosen by the producer of the intent (an `event_id`, an Idempotency-Key);
- **durable**;
- recorded **atomically with the effect**.

**3. In this project.** There are four dedupe layers, each with its own key:
- **Kafka consumer.** `processed_messages(event_id)` primary key, inserted in the handler's transaction (`commons/outbox/ProcessedMessageRepository.tryInsert`).
- **Ledger.** `UNIQUE (source_type, source_id)` on journals (`rewards/ledger/LedgerService`), so even a bypassed consumer can't double-post.
- **HTTP.** An `Idempotency-Key` header stored together with a request hash and the response (`commons/idempotency/IdempotencyService`, `IdempotentExecutor`):
  - same key and same body: the stored response is replayed;
  - same key and a different body: 422.
- **Saga steps.** Each remote call carries `ctx.idempotencyKey("<step>")`, derived from the saga id, so a retried authorize, reserve or capture is the same request to the other side (`booking/saga/steps/*`).

**4. Alternatives.**
- **A Redis "seen" set.** Fast, but not atomic with the effect and lost on eviction. Fine as a pre-filter only.
- **Natural idempotency.** "Set status=X" is idempotent; "add 10 coins" is not.
- **Conditional writes.** Version checks or `WHERE status='PENDING'`. The saga uses these too.

**5. Pitfalls.**
- **Dedupe in a separate transaction from the effect.** A crash between them loses or doubles the effect.
- **A dedupe key generated by the receiver.** Every retry gets a new key.
- **Storing the idempotency response before the effect commits.**
- **Expiring dedupe rows sooner than the longest redelivery window.**

**6. Questions.**
- *Exactly-once: possible?* Delivery, no. Effect, yes: deliver at least once and make the effect idempotent, with the dedupe record committed atomically with it. That is exactly what we claim, and no more.
- *Same Idempotency-Key, different body?* Reject with 422. Silently replaying would hand the second caller someone else's answer.
- *Why store successes only?* (`docs/notes/api-idempotency.md`) A business 409 such as `INSUFFICIENT_COINS` had no effect, so the same key may be retried after the user earns more. Stripe stores errors too, and that is defensible. It is a trade-off, not a rule.
- *Two concurrent requests with the same key?* The first inserts an IN_PROGRESS row under the unique key. The second sees it and gets 409 `IDEMPOTENCY_KEY_IN_PROGRESS` instead of executing again; a different body gets 422 `IDEMPOTENCY_KEY_REUSED` (`IdempotentExecutor`).
- *How long do you keep dedupe rows?* Longer than the longest possible redelivery, which is about Kafka retention plus DLQ replay time. If it is too short, a replayed message could apply twice.

**7. Snippet:**
```sql
INSERT INTO processed_messages(event_id, ...) VALUES (?, ...) ON CONFLICT DO NOTHING;
-- 0 rows -> duplicate: skip the effect, still ack
```

**8. Gotchas.** Idempotency is per *intent*, not per payload. Two genuine identical purchases need two event ids. A replayed 202 stays PENDING even after the booking is CONFIRMED, because the replay answers about the request, not about the current state. A dedupe table with no cleanup grows without bound.

---

## 3. Distributed systems theory

**1. Plain.**
- **CAP.** During a network partition you must choose between consistency and availability.
- **PACELC** adds the normal case: *else* you choose between latency and consistency.
- **Consistency models** say what a reader may observe: linearizable, sequential, causal, read-your-writes, eventual.

**2. Internals.**
- **Clocks.** Physical clocks drift, and NTP steps can move them backwards. Lamport clocks give a happens-before order; vector clocks detect concurrency. Never use wall-clock time to order events between machines.
- **Consensus.** Raft and Paxos agree on a log through majority quorums. They survive f failures out of 2f+1 nodes.
- **Leases and fencing.** A lease expires, but a paused process may still believe it holds it. A **fencing token** (a monotonic version) lets the resource reject the stale holder.
- **FLP.** No deterministic consensus is possible in a fully asynchronous system with even one crash. Real systems use timeouts, so they are partially synchronous.

**3. In this project.**
- **One source of truth per invariant.**
  - Seats: `booking_db` fare-bucket counters.
  - Coins: `rewards_db` wallet and ledger.
  - Money: `payment_db`.
  - The services are **eventually consistent with each other**, and the saga converges them.
- **Saga claims are leases with fencing.** A runner claims a saga row by bumping `version` and pushing `next_retry_at` out to the lease end, so no other worker finds it due. It then records the result with `WHERE id = :id AND version = :version` (`booking/saga/SagaRepository.claim`). A runner that paused past its lease loses the write. This is the version-as-fencing-token pattern.
- **Clocks.** Each instance uses its own injected `Clock`. The hold-expiry race test uses deliberately skewed clocks: the row lock decides the outcome, so skew moves timing but never yields two fates (`docs/notes/hold-expiry.md`).
- **Consensus.** We rely on Postgres (single primary) and Kafka's KRaft for it; we don't build our own.

**4. Alternatives.**
- **Distributed locks** (Redis Redlock, ZooKeeper or etcd) instead of DB row locks plus versions. Etcd or ZooKeeper wins when there is no shared database. Redlock without fencing is unsafe under GC pauses.
- **Synchronous cross-service consistency (2PC).** See topic 4.

**5. Pitfalls.**
- Treating a timeout as a failure: it means **unknown**.
- Ordering events by `created_at` across machines.
- A lease with no fencing token.
- Assuming the network is reliable, latency is zero, or the topology doesn't change (the fallacies of distributed computing).

**6. Questions.**
- *Is the system CP or AP?* Per operation:
  - Inside one service, the invariants are CP: Postgres transactions and row locks. Login rate limiting fails **closed** (503) when Redis is down, which is a CP choice.
  - Search is AP-ish: a cache with TTL, and fail **open** to the DB.
  - Across services it is eventually consistent, with the saga as the convergence mechanism.
- *What does a timeout tell you?* Nothing about whether the request executed. That is why `RemoteResult.Unavailable` carries `maybeExecuted`, and why the saga retries with the same idempotency key or compensates by reference.
- *How do you avoid two workers running the same saga step?* Claim with a version bump and a lease, then record with a version guard. A worker whose lease lapsed fails the guarded update and discards its result. The *remote* call may still have happened twice, which is fine because it was idempotent.
- *Explain fencing tokens.* A monotonically increasing number is handed out with each lease. The protected resource remembers the highest number it has seen and rejects lower ones. Our resource is the saga row itself, and `version` is the token.
- *Read-your-writes after booking?* `POST` returns 202 plus a `Location`. `GET /api/bookings/{id}` reads the primary, so the user sees their own booking straight away, even while its saga is still running.

**7. Snippet:**
```sql
UPDATE saga_instances SET version = version + 1, next_retry_at = :lease, updated_at = :now
 WHERE id = :id AND version = :version AND next_retry_at <= :now;   -- claim; 0 rows = not yours
```

**8. Gotchas.** "Eventually" needs a bound and a mechanism. Here the mechanism is the 1 s recovery runner and the hold sweeper, plus `ReconciliationService`, which is report-only. The CAP "C" (linearizability) is not the ACID "C" (invariants). A GC pause looks exactly like a network partition to everyone else.

---

## 4. Distributed transactions: 2PC, saga, TCC

**1. Plain.** A booking touches seats (booking_db), coins (rewards_db) and money (payment_db). There is no single transaction across all three. You either coordinate a commit (2PC) or chain local transactions with undo steps (a saga). TCC (Try/Confirm/Cancel) is a saga whose steps *reserve* first.

**2. Internals.**
- **2PC.** The coordinator sends *prepare*, every participant votes and holds its locks, then the coordinator sends *commit*. It **blocks** if the coordinator dies after prepare, and it needs XA support from every participant, including the card gateway, which won't offer it.
- **Saga.** A sequence of local transactions T1..Tn with compensations C1..Cn. It gives up isolation (ACD, no I), so intermediate states are visible. Countermeasures: semantic locks (a PENDING status), commutative updates, re-reading values.
- **The pivot** is the step after which the saga can no longer be compensated, so it must go forward. Steps after it must be retryable until they succeed.
- **Orchestration vs choreography.** A central state machine, against services reacting to each other's events.

**3. In this project** (ADR-15, ADR-16; `booking/saga/*`):
- **Forward path:** HOLD_INVENTORY, then RESERVE_COINS (TCC try), AUTHORIZE_PAYMENT (TCC try at the gateway), ISSUE_TICKET (**the pivot**), COMMIT_COINS, then CAPTURE_PAYMENT.
- **Persisted states:**
  - forward: STARTED → INVENTORY_HELD → COINS_RESERVED → PAYMENT_AUTHORIZED → TICKETED → COINS_COMMITTED → CONFIRMED;
  - compensation, in reverse: COMPENSATING_PAYMENT (void by merchant_ref) → COMPENSATING_COINS (release) → COMPENSATING_INVENTORY (release hold) → COMPENSATED.
- **Orchestrated and DB-driven.** The state lives in `saga_instances`, one step per claim (version plus lease). The step runs **outside** any DB transaction, and its result is recorded by a version-guarded update. It is kicked off right after the 202 (`SagaKickoff`) and resumed by the 1 s recovery runner (`jobs/BookingJobs`).
- **The decision table is pure:** `SagaTransitions`. ArchUnit enforces that no Spring or JDBC code is in `*Transitions`.
- **Retry or compensate.** `StepResult` is Done, Retry or Failed:
  - Retry backs off with `SagaBackoff` (capped exponential, equal jitter, 5 min cap) until `maxAttemptsBeforeCompensating`, then compensates if the saga is still compensable.
  - After the pivot it only retries forward.
- **The hold must outlive the payment.** `AuthorizePaymentStep` first extends the hold, up to a 15 min hard cap with a 10 min TTL. If the hold is already gone it fails with HOLD_EXPIRED rather than authorizing money for seats that no longer exist.

**4. Alternatives.**
- **2PC/XA.** Wins only when every participant is a database you control and you can afford blocking.
- **Choreography.** Wins for 2-3 loosely related steps owned by different teams. With 6 steps, compensations in reverse order and a pivot, the flow becomes implicit and hard to debug.
- **Async command/reply over Kafka** (ADR-16, rejected for now). Wins for long-running steps and decoupled availability. It costs correlation, reply topics and much harder tests. REST with idempotency keys plus a DB-driven orchestrator gives the same recoverability.
- **Temporal or Camunda.** These give the durable-execution engine for free. They win when there are many workflows. Here the engine is about 300 lines plus tests, and the point was to show the mechanics.

**5. Pitfalls.**
- **Compensations that aren't idempotent or retryable.** They must eventually succeed.
- **Compensating something that never happened.** A void for an authorization that never landed must return "nothing to void", not an error.
- **Running a step inside a DB transaction.** That holds a connection and locks during a remote call.
- **Losing the saga state in memory on a crash.**
- **Forgetting the isolation anomalies.** For example, a user sees PENDING coins as unavailable, which is the reservation acting as a semantic lock.

**6. Questions.**
- *Why is ISSUE_TICKET the pivot?* Once a PNR is issued, the customer has a ticket, and undoing it means a refund and cancellation flow, not a quiet compensation. Everything before it is a reservation that can be released. Everything after it (commit coins, capture) is a confirmation of an existing reservation, which is retryable and idempotent.
- *Payment authorize timed out. Did it charge?* Unknown. The saga retries `authorize` with the **same** idempotency key, so the gateway returns the original result if it executed. If retries run out, compensation calls `voidByReference(bookingId)`, which voids whatever exists under that merchant ref, or nothing. Compensation leaves a tombstone that refuses a late-arriving original. This is the "timeout after success" case; the e2e suite injects it as E02 (dropped response), and `SagaStepsTest` and `ResilientClientsTest` cover it too (`docs/failure-modes.md`).
- *Why orchestration?* There is one place to see where a booking is, one place to change the order, and a pure decision table to test exhaustively. The cost is a central component, but it is stateless: all state lives in the DB, and any instance can resume any saga.
- *How do you guarantee no orphan hold, reservation or authorization?* Every forward step is recorded before the next one starts, and recovery resumes from the recorded state. Compensation undoes exactly the recorded steps, in reverse. Holds also have a TTL backstop (the sweeper), and reservations have their own sweeper in rewards (`ReservationSweeper`). The e2e suite checks invariant 5 across all three DBs after each fault. The S26 cross-DB check after about 24k bookings found 0 orphan holds.
- *TCC vs a plain saga?* TCC's Try *reserves* (a coin reservation, a card authorization, a seat hold) instead of applying the change. Cancel then just releases it, and Confirm is cheap and can't fail on business grounds. The alternative, debiting coins and then crediting them back, makes ledger noise and briefly exposes the wrong balance.

**7. Snippet** (`AuthorizePaymentStep.execute`, abridged):
```java
return switch (payments.authorize(ref, cashPaise, token, ctx.idempotencyKey("authorize-payment"))) {
    case RemoteResult.Ok<Payment> ok when "DECLINED".equals(ok.value().status()) -> new StepResult.Failed("PAYMENT_DECLINED");
    case RemoteResult.Ok<Payment> ok        -> StepResult.done(Map.of("payment_id", ok.value().paymentId().toString()));
    case RemoteResult.Rejected<Payment> r   -> new StepResult.Failed("PAYMENT_" + r.errorCode());
    case RemoteResult.Unavailable<Payment> u -> new StepResult.Retry(u.reason());   // unknown != failed
};
```

**8. Gotchas.** "Compensated" does not mean "never happened": the void is visible in the gateway's history. A saga needs its own idempotency key per step *and* per compensation (`authorize-payment` vs `void-payment`). Measured: the server-side saga p95 was 178 ms at 40 bookings/s; overload shows up as queueing, not as errors (topic 6).

---

## 5. Outbox, CDC, event sourcing, CQRS

**1. Plain.** "Write to the DB and publish an event" is a dual write: either half can fail on its own. The **transactional outbox** writes the event into a table in the *same* transaction as the state change, and a separate publisher sends it later.

**2. Internals.**
- **Polling publisher.** Reads unsent rows in order, sends them, marks them sent. Delivery is at least once.
- **CDC (Debezium).** Tails the WAL through a replication slot. Lower latency and commit order, but it costs Kafka Connect plus a slot to operate.
- **Event sourcing.** The events *are* the state, and the current state is a fold over them.
- **CQRS.** Separate write and read models, usually fed by events.

**3. In this project.**
- **Outbox** (`commons/outbox/OutboxRepository`, `OutboxPublisher`, `OutboxSender`):
  - rewards publishes every 200 ms, booking every 500 ms (`RewardsJobs`, `BookingJobs`);
  - one publisher at a time through `pg_try_advisory_xact_lock`, so order per aggregate holds;
  - a batch **stops at the first failed send** instead of skipping, which would reorder;
  - the payment simulator reuses the same outbox for webhooks (`payment/webhook/WebhookSender`).
- **Not event-sourced, but ledger-shaped.** The ledger is append-only double entry (`rewards/ledger`). Balances in `wallets` are a derived cache, and `ReconciliationService` recomputes them from journals nightly and *reports* drift; it does not auto-repair.
- **CQRS-lite.** Search reads come from a Redis cache-aside over the fare tables. User reads use keyset pagination over the write tables. There is no separate read store.

**4. Alternatives.**
- **CDC.** Wins at high volume or when you need strict commit order.
- **Listen/notify** to wake the poller. Wins for lower latency with no extra infrastructure.
- **Full event sourcing.** Wins when the history *is* the product (audit, temporal queries). It costs schema evolution of events forever, plus snapshotting.

**5. Pitfalls.**
- Publishing before the commit (phantom events).
- Concurrent publishers without leader election, which reorders events.
- Never cleaning the outbox (there is a cleanup cron at 03:30 UTC).
- Consumers that assume exactly-once.

**6. Questions.**
- *Why not publish to Kafka inside the transaction?* Kafka isn't part of the Postgres transaction. A commit followed by a failed send loses the event; a send followed by a rollback publishes a lie. The outbox makes the event commit with the state.
- *Outbox publisher crashes after sending, before marking sent?* The row is re-sent on the next run, which is a duplicate, and consumers dedupe on `event_id`. That is at-least-once by design.
- *Why poll rather than CDC?* One less system to run, and 200-500 ms of latency is fine for these events. I'd switch if volume made polling expensive, or if publishing latency mattered.
- *Is your ledger event sourcing?* It is the accounting cousin. Journals are immutable and corrections are new journals (clawback), never updates. Unlike full ES, the wallet balance is also stored, and checked against the ledger.
- *How do you keep the read model consistent?* The search cache has a 45 s ± 15 s TTL and accepts staleness. Seat availability shown in search is advisory, and only the hold decrements real counters.

**7. Snippet:**
```java
tx.executeWithoutResult(s -> {
    holds.insert(...);                          // state change
    outbox.append("booking.events.v1", ...);    // same transaction
});
```

**8. Gotchas.** The outbox gives order *per publisher*, so a second unsynchronised publisher breaks it. An outbox row's id should be UUIDv7 (time-ordered) for index locality. "Stop at first failure" means one poison row blocks the outbox, so alert on outbox age (`docs/runbook.md`).

---

## 6. Resilience: timeouts, retries, backoff, circuit breakers, bulkheads, rate limiting

**1. Plain.** Remote calls fail slowly. **Timeouts** bound the wait, **retries** absorb blips, **backoff with jitter** keeps retries from synchronising, a **circuit breaker** stops calling something that is down, a **bulkhead** caps concurrency per dependency, and **rate limiting** protects you from callers.

**2. Internals.**
- **Breaker states.** CLOSED → OPEN when the failure rate crosses a threshold over a window. OPEN → HALF_OPEN after a wait. HALF_OPEN closes again after successful probes.
- **Backoff.** Exponential backoff: `base · 2^n`, capped. *Full jitter* picks uniformly in [0, d]; *equal jitter* picks d/2 + uniform(0, d/2).
- **Token bucket.** Capacity C, refill rate r. A request takes a token or is refused. Bursts up to C are allowed.
- **Little's Law.** L = λ·W: concurrency = throughput × latency. It sizes pools and explains queues.

**3. In this project.**
- **`booking/clients/ResilientHttp` and `ResilienceSettings`** (Resilience4j core, used programmatically):
  - connect timeout 500 ms and read timeout 2 s;
  - 3 attempts with a 100 ms first backoff;
  - breaker at 50% failures over 20 calls, open for 10 s;
  - semaphore bulkhead of 10 with a 50 ms wait;
  - one instance per downstream.
  - These are **defaults, not tuned values**, and S26 didn't tune them.
- **`RemoteResult`** classifies every outcome as Ok, Rejected or Unavailable(maybeExecuted). Only Unavailable is retried.
- **Saga-level retry.** `SagaBackoff` (equal jitter, 5 min cap) plus the attempt budget, layered *above* the short in-line retries.
- **Consumer retry.** Topic tiers (topic 1), so in-line retries never block a partition.
- **Rate limiting** (`commons/ratelimit`, `token_bucket.lua`, ADR-22):
  - one atomic Redis Lua script per request;
  - login and register **fail closed** (503 when Redis is down), while booking and search fail open;
  - Nginx overwrites `X-Forwarded-For` with `$remote_addr`, so the limiter key can't be spoofed. I found that spoof during the S25 live check.
- **Measured overload** (`docs/benchmarks.md`):
  - at 60 bookings/s offered, sagas completed at about 19/s;
  - at 80/s, the booking Hikari pool sat at 10/10 with about 200 threads waiting;
  - client polling made it worse.
  - The limit was the connection pool and the bulkheads (Little's Law). More kick-off threads helped only a little: 18.9/s vs 21.8/s.

**4. Alternatives.**
- **Spring Retry.** Has no breaker or bulkhead.
- **A service mesh** (Envoy) for retries and breakers. Wins with many services and polyglot clients, but hides the policy from the code.
- **A thread-pool bulkhead.** Wins when you also need to time out the caller asynchronously.
- **Leaky bucket or sliding window** limiters. Smoother, but no bursts.

**5. Pitfalls.**
- **Retries at every layer multiply:** 3×3×3 = 27 calls.
- **Retrying non-idempotent calls.**
- **No jitter,** which gives a thundering herd.
- **Timeouts longer than the caller's timeout.**
- **A breaker that counts 4xx as failures.**
- **Rate limiting on a spoofable key.**

**6. Questions.**
- *Where do you retry: client, saga, or both?* Short in-line retries for blips (3 attempts, about 100-400 ms total). The saga retries for longer outages, with a durable schedule that survives restarts. The layers are deliberately different in time scale, and every retried call is idempotent.
- *Why equal jitter in the saga?* It guarantees at least half the delay, so a retry doesn't fire immediately, while still spreading retries. Full jitter spreads better but can retry almost at once.
- *How do you pick timeouts?* From the downstream's measured p99.9 plus margin, and always shorter than the caller's own deadline. The values here are starting points; S26 measured latency but not dependency p99s under failure.
- *Fail open or fail closed?* By the cost of being wrong. Login protects against credential stuffing, so failing open would turn off the defence exactly when Redis is under attack. Search failing open just costs DB load.
- *What did load testing teach you?* Saturation came from the 10-connection Hikari pool and the bulkheads, not the CPU. Client polling amplified overload, because more requests meant more contention for the same pool. Cached search held a p95 of 2.5-3 ms up to 2,000 requests/s. All of this was measured on one 8 GiB laptop that also ran the infrastructure, so the absolute numbers mean little; the *shape* is the lesson.

**7. Snippet** (`SagaBackoff.delay`):
```java
int exponent = Math.min(Math.max(attempt - 1, 0), 30);
long ceiling = Math.min(cap.toMillis(), base.toMillis() << exponent);
long half = ceiling / 2;
return Duration.ofMillis(half + (half == 0 ? 0 : random.nextLong(half + 1)));
```

**8. Gotchas.** A circuit breaker on a shared dependency (one for rewards *and* payment) lets one outage take down both. An open breaker returns `Unavailable(maybeExecuted=false)`, which is the one case where we *know* nothing happened. Rate-limit 429s need `Retry-After`, or well-behaved clients can't back off.

---

## 7. Caching, sharding, consistent hashing

**1. Plain.**
- **Cache-aside:** read the cache; on a miss, load from the DB and fill the cache.
- **Sharding** splits data across nodes by key.
- **Consistent hashing** maps keys to a ring, so adding a node moves only about 1/N of the keys.

**2. Internals.**
- **Stampede (dogpile).** Many misses at once all hit the DB. Fixes: single-flight per key, early refresh, TTL jitter.
- **Invalidation.** TTL, explicit delete on write, or versioned keys.
- **Consistent hashing details.** Virtual nodes smooth out the load. Rendezvous hashing is an alternative. Kafka partitions keys with `murmur2(key) % partitions`, which is **not** consistent hashing, so changing the partition count remaps keys.

**3. In this project.**
- **Search cache** (`booking/flights/SearchCache`):
  - Redis cache-aside;
  - TTL of 45 s ± 15 s jitter;
  - `SingleFlight` collapses concurrent misses per key within one JVM;
  - **fails open** to the DB if Redis is down (`SearchCacheFailOpenTest`).
- **Measured at 1,000 requests/s:** cache on vs off gave 765 vs 59,792 booking_db commits and Postgres CPU of 1% vs 14% (`docs/benchmarks.md`).
- **Never cached:** availability is never read from the cache to decide a sale. Wallet balances are never cached (`docs/notes/api-idempotency.md`).
- **No sharding.** Each service has one database, which is database-per-service partitioning by domain, not sharding. The natural shard keys would be `user_id` for rewards (every wallet, lot and ledger operation is per user) and `flight_instance_id` for inventory.

**4. Alternatives.**
- **Write-through or write-behind.** Wins when reads must see writes at once.
- **A local Caffeine cache.** Wins for tiny hot sets; there are N copies to invalidate.
- **Read replicas.** Wins when you need fresh-ish reads and the queries are varied.
- **Range sharding.** Good for range scans, but creates hotspots.
- **Hash sharding.** Even load, but range queries fan out.

**5. Pitfalls.**
- Caching negative results forever.
- Using a cache for correctness.
- Identical TTLs that expire together.
- Unbounded keys (cache every query permutation).
- Resharding without a dual-read period.

**6. Questions.**
- *Why cache search but not seat counts?* Search tolerates 45 s of staleness, because the price and availability shown are advisory. The hold's conditional decrement is the truth. A stale seat count can only make a search *look* available; the hold then refuses it.
- *How do you prevent a stampede?* With single-flight per key per JVM, plus TTL jitter so keys don't expire together. Across JVMs you'd add a short Redis lock or early probabilistic refresh. That isn't done here, and with N instances, up to N loaders per key can still happen.
- *How would you shard rewards?* By `user_id`. The wallet, lots and reservations are all per user, and the ledger's system accounts would need per-shard sub-accounts. The cross-user query is reconciliation, which would run per shard.
- *Consistent hashing vs modulo?* Modulo remaps almost everything when N changes, while a consistent ring moves about K/N keys. Kafka uses modulo, which is why the partition count is fixed up front.
- *What does Redis being down do?* Search serves from the DB (fail open, slower); login and register refuse (fail closed); booking rate limits fail open. Each choice is documented in ADR-22, ADR-26 and `docs/failure-modes.md`.

**7. Snippet:**
```java
// the idea, simplified: on a miss, one loader per key per JVM
return singleFlight.run(key, () -> cache.get(key).orElseGet(() -> {
    var r = repo.search(q); cache.put(key, r, ttlWithJitter()); return r; }));
```

**8. Gotchas.** Single-flight in one JVM is not single-flight across a cluster. A cache key must include every query parameter. The measured gain (about 78× fewer commits) came from a small hot query set; a long-tail query mix would cache far less.

---

## 8. API design

**1. Plain.** A good API has resources as nouns, standard status codes, idempotent retries, stable pagination, machine-readable errors and an explicit version.

**2. Internals.**
- **Method semantics.** GET, PUT and DELETE are idempotent; POST is not, unless it uses an idempotency key.
- **202 Accepted plus `Location`** is the pattern for asynchronous work.
- **Keyset pagination** (`WHERE (created_at, id) < (:c, :i) ORDER BY ... LIMIT n`) is stable under inserts and O(log n) per page, whereas OFFSET is O(offset).
- **RFC 9457 (problem details):** `type`, `title`, `status`, `detail` plus extension fields.

**3. In this project.**
- **`POST /api/bookings`** returns 202 with `Location`, and is idempotent per user with `Idempotency-Key` (`booking/bookings/BookingController`, `BookingService`). The booking row, its passengers and the first saga row are written in one transaction.
- **Keyset cursors**, opaque and URL-safe base64 (`rewards/api/Cursor`, `booking/bookings/BookingCursor`).
- **Errors.** `ProblemDetail` with a stable `error_code` from `commons/.../GlobalExceptionHandler`: 409 `INSUFFICIENT_COINS`, 422 for idempotency key reuse, 429 with `Retry-After`, 503 `RATE_LIMITER_UNAVAILABLE`.
- **Internal API.** `/internal/**` endpoints are for service tokens only, and the edge returns 404 for them (`ops/nginx/nginx.conf`).
- **Docs.** OpenAPI at `/v3/api-docs`; Bruno collections in `docs/api/bruno`.

**4. Alternatives.**
- **gRPC.** Wins for internal, typed, streaming, low-latency calls.
- **GraphQL.** Wins for client-driven aggregation.
- **Webhooks or SSE** instead of polling. Wins for latency and server load; polling was measured to amplify overload.

**5. Pitfalls.**
- 200 with an error body.
- OFFSET pagination on big tables.
- Leaking internal ids or stack traces.
- Breaking changes without a version.
- POST without idempotency for payments.

**6. Questions.**
- *Why 202, not 201?* The booking isn't done when the request returns, because the saga runs on. 202 is honest, and the client's connection never becomes part of correctness.
- *How do clients learn the outcome?* They poll `Location`. S26 showed polling adds load under overload, so the next step would be SSE or webhooks, plus `Retry-After` on GET to slow pollers down.
- *How do you version?* URL major versions for the public API. The event topics carry `.v1`, and payload changes are additive, with consumers ignoring unknown fields.
- *Why keyset pagination?* It is stable while new rows arrive, needs no count, and costs a constant amount per page. The cursor is opaque, so the key can change later.
- *What makes a good error response?* A stable machine code, a human detail, the correlation id, and no internals. Clients switch on `error_code`, never on the message.

**7. Snippet:**
```
POST /api/bookings   Idempotency-Key: 7f3…
→ 202 Accepted  Location: /api/bookings/0193…  {"status":"PENDING"}
```

**8. Gotchas.** An idempotent replay returns the *original* response, not the current state. A 429 without `Retry-After` makes retries hammer you. An opaque cursor still needs validation, since a tampered cursor gets a 400, not a 500.

---

## 9. Security

**1. Plain.**
- **Authentication** answers "who are you"; **authorization** answers "what may you do".
- **JWTs** are signed claims that services can verify without calling the issuer.
- **Defence in depth:** an edge proxy, rate limits, least-privilege tokens, security headers and dependency scanning.

**2. Internals.**
- **RS256 vs HS256.** With RS256 the issuer signs with a private key and everyone else verifies with the public key, so verifiers can't mint tokens. HS256 shares one secret with every verifier.
- **Revocation and refresh.** Short access TTLs keep revocation lag small. Refresh-token rotation with **reuse detection**: if a rotated token comes back, assume theft and revoke the whole family.
- **Passwords:** a slow adaptive hash (BCrypt, Argon2).

**3. In this project.**
- **Issuer.** Rewards issues RS256 access tokens (15 min) and refresh tokens (30 d). Rotation has reuse detection: on reuse the family is revoked (`rewards/auth/AuthService`, ADR-21). Logout adds the access token to a denylist (`AccessTokenDenylist`).
- **Verifiers.** Booking validates user tokens with the **public key only** (`booking/auth/UserTokenKeys`). Service-to-service calls use separate service tokens for `/internal/**`.
- **Keys** come from `AUTH_KEYS_DIR`; `make keys` writes them to the gitignored `ops/keys`. No keys are committed.
- **Passwords** use BCrypt.
- **Edge and limits:**
  - security headers, rate limits, and 404 at the edge for `/internal`, `/admin`, `/actuator` and `/payments`;
  - an OWASP dependency-check profile (`-Powasp`) and CI workflow. It has **not run on GitHub**, because the branch was never pushed.
- **Payment simulator:** an API key filter, and the card is only ever a simulated token. **Not PCI-DSS**, and no real card data exists.

**4. Alternatives.**
- **Opaque tokens plus introspection.** Wins for instant revocation, at a network call per request.
- **mTLS between services.** Wins for strong service identity, but needs a PKI or mesh.
- **An external IdP** (Keycloak, Auth0). Wins in production.

**5. Pitfalls.**
- Accepting `alg: none` or algorithm confusion: pin RS256.
- Long-lived access tokens.
- Keying rate limits on `X-Forwarded-For` straight from the client.
- Secrets in the repo.
- Duplicate or conflicting security headers from proxy and app (found and fixed in S25).

**6. Questions.**
- *Why RS256?* Booking can verify, but it can't mint user tokens. A compromised booking service can't impersonate users to rewards.
- *How do you revoke a JWT?* Keep the TTL short (15 min), add a denylist by `jti` on logout, and revoke the refresh family on reuse.
- *What is refresh-token reuse detection?* Each refresh rotates the token: the old one becomes ROTATED and a new one is issued in the same family. Presenting a ROTATED token means two parties hold it, so revoke the whole family. The cost is that a legitimate client racing itself gets logged out; that is accepted and documented.
- *How did you find the XFF spoof?* During the S25 live edge check, by sending a forged `X-Forwarded-For` header. The limiter keyed on it, so each fake IP got a fresh bucket. The fix: Nginx overwrites the header with `$remote_addr`, and Spring trusts forwarded headers only behind the edge.
- *Is this PCI compliant?* No. Nothing here is a real card, network or gateway, and the docs say so. What carries over is the shape: tokenised cards, idempotent authorize, capture and void, and webhook dedupe.

**7. Snippet** (`ops/nginx/nginx.conf`):
```nginx
proxy_set_header X-Forwarded-For $remote_addr;   # overwrite, never append client-supplied
```

**8. Gotchas.** A JWT's claims are signed, not encrypted, so they are readable by anyone. The simulator's webhooks are HMAC-signed over the timestamp and the raw body. A receiver must verify before parsing, because re-serialised JSON won't match. Failing closed on login means a Redis outage blocks logins; that is the deliberate trade.

---

## 10. Payments domain (simulated)

**1. Plain.** Card payments happen in two steps:
- **authorize** reserves funds on the card;
- **capture** actually takes them.

A **void** cancels an authorization before capture, and a **refund** returns captured money. Gateways are asynchronous and send **webhooks**.

**2. Internals.**
- **The authorization hold expires** after days if it is not captured.
- **Partial capture** and **partial refund** exist.
- **Gateway idempotency keys** are standard: Stripe's `Idempotency-Key` is the model.
- **Webhooks** are delivered at least once and may arrive out of order. Receivers dedupe on the event id and re-fetch the state.
- **Reconciliation** matches internal records against the gateway's settlement files.

**3. In this project** (`payment-simulator`, ADR-19):
- **Endpoints:** authorize, capture, void and refund, each with an `Idempotency-Key`. The state machine is in `payment/domain/PaymentTransitions`, a pure decision table.
- **Chaos knobs** at `/admin/chaos`: declines, latency, errors, timeout after success, duplicate webhooks (`payment/chaos`).
- **Webhooks** go out from an outbox at least once, in order, with a `Webhook-Id` header, and are duplicated under chaos (`payment/webhook/WebhookSender`).
- **The saga** authorizes before the pivot and captures after it. Compensation is `voidByReference(bookingId)`.
- **Money** is a `long` number of paise everywhere (invariant 6).
- **S26 cross-DB check:** 24,190 CONFIRMED bookings matched 24,190 CAPTURED payments exactly. One stray AUTHORIZED payment came from a *manual* S14 demo outside any saga, which is precisely what payment reconciliation should flag. A report-only version now exists, added after S35: booking's nightly `PaymentReconciliation` checks ended cash bookings against the gateway, and payment exposes `payment.authorizations.expired_uncaptured` for authorizations that no booking owns.

**4. Alternatives.**
- **Direct sale (auth plus capture at once).** Wins for instant digital goods, but needs a refund, not a void, when a later step fails.
- **Capture at issue vs at departure.** Airlines capture at ticketing.

**5. Pitfalls.**
- Capturing before the ticket exists.
- Treating a timeout as a decline and charging twice on retry.
- Floating-point money.
- Trusting webhook order.
- Unsigned webhooks, or verifying the signature after parsing the JSON.
- No reconciliation.

**6. Questions.**
- *Why authorize-then-capture?* The money is reserved, not taken, until the ticket exists. If ticketing fails, the void releases the authorization with no refund and no fee.
- *Gateway timed out on capture after the ticket was issued.* We are after the pivot, so we retry capture with the same key forever, backed off. The gateway returns the original capture if it happened. Alerting fires on sagas stuck in TICKETED.
- *How do you handle duplicate webhooks?* Dedupe on `Webhook-Id`, and treat the webhook as a hint: re-read the payment state rather than trusting the payload's order. Honest status: the simulator *sends* duplicates, but booking has no webhook receiver yet (the saga learns outcomes from the synchronous responses), so that consumer is design, not code.
- *Why integer paise?* `0.1 + 0.2 != 0.3`. With integers, sums are exact, and rounding happens only at explicit conversion points. `Money` uses basis-point maths that floors.
- *What would real integration add?* Tokenisation through a PCI vault, 3-D Secure (SCA) flows, settlement-file reconciliation, chargebacks and disputes, signed webhooks, and multi-currency. None of it is in scope here.

**7. Snippet:**
```java
payments.voidByReference(ctx.bookingId().toString(), ctx.idempotencyKey("void-payment"));
// by merchant ref: voids an auth we never heard back about, or returns "nothing to void"
```

**8. Gotchas.** A void after capture is a refund (a different call with different fees). An authorization hold expiring silently looks like a decline at capture time. An idempotency key must be scoped per operation, because the same key for authorize and capture would collide.

---

## 11. Travel domain (simulated)

**1. Plain.**
- **Flights** are scheduled; each dated **flight instance** sells seats in **fare buckets** (booking classes with prices).
- A **hold** reserves seats for a few minutes during checkout.
- A **PNR** is the booking record locator.
- Airlines **overbook** on purpose; this project does not.

**2. Internals.**
- Real systems use a GDS or NDC and inventory nested by booking class: lower buckets close first, under revenue management.
- Ticketing (the e-ticket number) is separate from the PNR.
- TTLs on holds come from the airline's or GDS's ticketing time limits.

**3. In this project.**
- **Fare buckets.** A schedule seeds 90 days of instances and buckets (`booking/flights/FlightSeeder`, and a daily cron at 00:15 IST in `BookingConfig`). Inventory is a **counter per fare bucket**, not seat rows (ADR-17).
- **Holds:** `UPDATE fare_buckets SET seats_available = seats_available - :n, version = version + 1 WHERE id = :id AND seats_available >= :n` (`booking/inventory/HoldService`, `FareBucketRepository`). The row lock serialises concurrent holds, and 0 rows updated means sold out (invariant 1: never negative, never oversold).
- **Hold expiry.** TTL 10 min, extendable to 15 min. `HoldSweeper` runs every 5 s with `SKIP LOCKED`, in batches of 100. A confirm checks `expires_at > now` itself, so a late sweep can't let an expired hold be confirmed.
- **PNR:** six characters, generated in `IssueTicketStep` (`PnrGenerator`). The unique constraint plus a savepoint retry handles collisions.
- **S26:** 5,275 fare buckets were exact after about 24k bookings, with 0 negative.

**4. Alternatives.**
- **Seat rows** (one row per seat). Wins for seat maps; costs many more rows and locks.
- **Redis counters for holds.** Fast, but then the truth lives in two stores.
- **Holding a long DB transaction during checkout.** Never: it holds locks across user think time.

**5. Pitfalls.**
- A check-then-decrement race (`SELECT available` then `UPDATE`).
- Expiry driven by in-memory timers that a crash loses.
- Confirming an expired hold.
- Hot rows on popular flights: every hold on one bucket serialises.

**6. Questions.**
- *How do you prevent overselling?* A single conditional `UPDATE ... WHERE seats_available >= n`: the check and the decrement are one atomic statement under a row lock. Tests run real threads behind a `CyclicBarrier` and assert the exact number sold; the break-it check (removing the guard) made them fail.
- *A hold expires during payment?* Before authorizing, the saga extends the hold, up to its hard cap. If the hold is already gone, it fails with HOLD_EXPIRED and doesn't authorize. If the hold expires after the authorization, the confirm (`expires_at > now`) fails, and the saga compensates: void, release coins, release the hold (a no-op, since it was already swept).
- *What about a very popular flight?* Holds on one bucket serialise on its row. The cure is to split the bucket into N sub-counters and pick one at random, accepting a slight "sold out while seats remain" effect. That isn't done here.
- *Why counters, not seats?* Economy is fungible until seat selection, and a counter makes the invariant a single `CHECK (seats_available >= 0 AND seats_available <= seats_total)` (V002).
- *Is this connected to an airline?* No. Schedules, fares and PNRs are simulated.

**7. Snippet:**
```sql
UPDATE fare_buckets SET seats_available = seats_available - :n, version = version + 1
 WHERE id = :id AND seats_available >= :n;      -- 1 row: held; 0 rows: sold out
```

**8. Gotchas.** The search result's seat count is advisory, and only the hold's decrement is real. The sweeper's lag (up to about 5 s) delays resale but never correctness. A PNR is not a ticket number; real systems have both.
