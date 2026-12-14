# Consumer reliability: idempotent consumer, retry topics, DLQ (S10)

Code: `rewards-service` package `messaging`, plus the dedupe step in `txn/CardTransactionEventHandler`. Decisions: ADR-12, ADR-14.

## The guarantee
Kafka delivers **at least once**. A record can arrive twice after a rebalance, a crash before the offset commit, or a producer retry. We do not claim exactly-once delivery. We claim exactly-once **effect**: however many times a record arrives, its coins are credited once.

The effect, the dedupe record and the state change are committed in **one Postgres transaction**. The Kafka offset is committed **after** that transaction. A crash can therefore only cause one of two things:
- The transaction never committed. The record is redelivered, and the work happens for the first time.
- The transaction committed but the offset didn't. The record is redelivered, and dedupe makes it a no-op.

## Flow per record
```
listener (manual ack)
  └─ CardTransactionProcessor.process
       ├─ parse + schema check ──fail──▶ DLQ (POISON)
       ├─ handler.handle (ONE DB tx)
       │    ├─ INSERT processed_messages ... ON CONFLICT DO NOTHING ─0 rows─▶ DUPLICATE
       │    ├─ advisory lock on external_txn_id, then the state machine
       │    ├─ APPLIED ─▶ effect (+ outbox event) ─▶ COMMIT
       │    └─ anything else ─▶ ROLLBACK (the dedupe row too, so the event stays retryable)
       ├─ IllegalArgumentException (unknown type) ─▶ DLQ (POISON)
       ├─ other exception ─▶ in-process retry with backoff + jitter (3x) ─▶ retry topic (TRANSIENT)
       ├─ OUT_OF_ORDER ─▶ retry topic
       └─ ILLEGAL ─▶ DLQ (ILLEGAL_TRANSITION)
  └─ ack.acknowledge()   ← only after the DB commit, or after the retry/DLQ copy is acknowledged by the broker
```

## Layers of idempotency
Each layer catches duplicates the others would miss, and in the common case they overlap:
1. **`processed_messages(consumer, message_id)`** stops an exact redelivery of the same event id.
2. **The state machine** stops the same business event under a *new* event id. An example is a producer re-sending CLEARED with a fresh id: CLEARED→CLEARED is DUPLICATE.
3. **`ledger_journals UNIQUE(source_type, source_id)`** means a second EARN post for one transaction can never produce a second journal.
4. **`card_transaction_events.message_id UNIQUE`** stops one event id from being reused for a *different* transaction.

**Break-it notes.** These checks were done when the session was implemented:
- Removing the rollback for non-APPLIED outcomes made `clearedBeforeAuthorizedIsOutOfOrder...` fail. The retried CLEARED came back as DUPLICATE and earned nothing.
- Making the processor throw on a poison message, instead of dead-lettering it, made `aPoisonMessage...DoesNotBlockItsPartition` time out. The partition was stuck behind the poison message.
- Removing only the `processed_messages` check does **not** make the 5x-duplicate test fail, because layer 2 catches it. That is deliberate redundancy, not a weak test.

## Retry topics: non-blocking retries
An out-of-order event (CLEARED before AUTHORIZED) cannot be applied yet. Waiting for it in place would block every later record in that partition, including other cards' events: **head-of-line blocking**. Instead:
- It is copied to `card.transactions.retry.5s` with `x-not-before = now + 5s`, and the main offset moves on.
- The retry listener (its own container, so its own consumer) reads the head record. If it isn't due yet, `ack.nack(remaining)` re-seeks and pauses only that partition, without blocking `poll()`. That keeps the consumer within `max.poll.interval.ms`, so it isn't evicted from the group.
- Hop 1 goes to the 5s topic, hops 2-4 to the 1m topic, and anything after that to the DLQ (`max-retry-attempts`, default 4).

Ordering caveat: once an event detours through a retry topic, later events for the same card can overtake it. The state machine absorbs this: each event either applies, waits again, or is a duplicate. Ordering per card is therefore *logical* (state-machine order), not strict arrival order.

## In-process retries
Transient errors (deadlock `40P01`, a connection blip) are retried in the listener thread first, up to 3 times. The delay uses exponential backoff with **equal jitter**: a random value in [cap/2, cap], where cap = min(max, base·2ⁿ⁻¹). The jitter stops a fleet of consumers that all failed at once (for example, after a DB failover) from retrying in lockstep. The floor at cap/2 guarantees a real pause, unlike full jitter, which can choose 0.

## DLQ and replay
DLQ records keep the original key and value, plus headers giving the reason, message, stack trace, original topic, partition and offset, and attempt count (see `docs/event-contracts.md`). `make replay-dlq` re-sends a **snapshot** of the DLQ, meaning only the records present when it starts, to each record's original topic. It commits progress per record under its own group, `rewards-dlq-replay`. Replay is safe to repeat because the consumer is idempotent. A record that fails again simply returns to the DLQ.

## When routing itself fails
If the broker rejects the copy to a retry topic or the DLQ, the listener throws without acknowledging. `DefaultErrorHandler(FixedBackOff(1s, unlimited))` redelivers the record until Kafka recovers. Blocking that partition is correct here, because nothing could be routed anyway.

## Rebalances and commit strategy
- `enable-auto-commit=false` and `ack-mode=manual`. Acknowledged offsets are committed when the listener finishes the current poll batch. A rebalance or crash mid-batch replays the unacknowledged tail, which is harmless because of dedupe.
- `max-poll-records=100`. Normally a batch takes well under `max.poll.interval.ms` (5 min). **Known limitation:** during a DB outage, each attempt can block for Hikari's connection timeout (30s by default). Three attempts per record times 100 records can exceed the poll interval. The consumer is then evicted and the batch is redelivered. That is safe because of dedupe, but noisy. Mitigations, not yet applied: a lower `max-poll-records`, a shorter `connection-timeout`, or pausing the container while the DB health check is down.
- Partitions (6) cap parallelism. `main-concurrency=3` gives each consumer thread two partitions.

## Verified run (2026-12-12, local Compose stack)
`make simulate ARGS="--count=500 --users=20 --duplicate-pct=0.10 --out-of-order-pct=0.05 --refund-pct=0.05 --seed=42"` published 1,064 events. rewards-service consumed them all: 24 retry-topic hops and 0 dead letters. Every transaction reached a final state (467 CLEARED, 25 REFUNDED, 8 REVERSED). SQL checks across the whole DB found 0 unbalanced journals, 0 wallets where `available + reserved ≠ ledger balance`, 0 wallets where `available ≠ sum(unexpired lots)`, and 0 transactions with more than one EARN journal.

## Design choices and trade-offs
| Choice | Rejected | Why / when the alternative wins |
|---|---|---|
| Dedupe row in the same DB tx | Redis or in-memory seen-set | Not atomic with the effect, and lost on eviction or restart. Acceptable only as a fast-path filter in front of a durable check |
| Hand-rolled retry routing with ADR-12 topic names | Spring `@RetryableTopic` | It classifies by exception, but OUT_OF_ORDER is a *result*, not an exception. Its topic naming and DLT conventions would also override ADR-12's names. It wins for pure exception-driven retries |
| Separate listener container per retry tier | One container for all topics | `nack(sleep)` pauses that consumer's partitions, so with one container a pending retry would delay the main topic |
| `nack(Duration)` to wait for `x-not-before` | `Thread.sleep` in the listener | Sleeping risks exceeding `max.poll.interval.ms` and triggering a rebalance |
| Retry topics | Blocking retries on the main partition | Blocking keeps strict order but one bad record stalls a whole partition. It wins when strict per-key order matters more than throughput and a state machine can't absorb reordering |
| Kafka transactions (`read_committed` + transactional producer) | — | They only cover Kafka→Kafka. Our side effect is in Postgres, so the DB transaction plus dedupe is what makes the effect happen exactly once |
| Snapshot-based DLQ replay | Replay "until empty" | A record that fails again would loop forever |

## Addendum: dedupe retention (after S35)
`processed_messages` used to grow forever. Rewards now deletes rows older than 30 days, nightly at 04:00 UTC, 1,000 per DELETE, using an index on `processed_at`.
- **Why 30 days.** A redelivery cannot arrive later than Kafka's retention (7 days by default) plus however long a DLQ record waits for `make replay-dlq`. Thirty days covers both, with room to spare.
- **Why it's safe even past that.** The dedupe row is the fast first check, not the only one:
  - a very late redelivery of a CLEARED event finds the transaction already CLEARED, and the state machine answers DUPLICATE;
  - the ledger's `UNIQUE (source_type, source_id)` backs that up.

  `aRedeliveryAfterItsDedupeRowWasPurgedStillNeverDoubleCredits` purges the row and redelivers: the result is DUPLICATE, one credit, and one outbox event.
- **Break-it.** Without the cutoff filter in the purge, a recent row was deleted too, and its duplicate was treated as new.

