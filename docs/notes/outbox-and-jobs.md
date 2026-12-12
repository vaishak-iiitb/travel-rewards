# Outbox publisher and background jobs (S11)

Code:
- `platform-commons` `outbox/OutboxPublisher`, `OutboxSender`, `OutboxRow`.
- `rewards-service` `jobs/` (`KafkaOutboxSender`, `CoinExpiryService`, `ReservationSweeper`, `ReconciliationService`, `RewardsJobs`, `JobsConfig`).

Decisions: ADR-07, ADR-13, ADR-30.

## The dual-write problem, solved twice
A business change and its event must either both happen or both not happen. Writing to Postgres and then to Kafka can fail between the two, losing the event. Writing to Kafka first can publish an event whose transaction then rolls back.

The **transactional outbox** writes the event as a row in the *same* DB transaction (S3/S9). A separate **publisher** then moves rows to Kafka.

## Publisher algorithm
```
every 200ms, repeat until a batch is empty:
  BEGIN
    SELECT pg_try_advisory_xact_lock(LOCK_KEY)    -- false: another instance is publishing, stop
    SELECT ... FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED
    for each row, in id order: kafka.send(topic, key=aggregate_id, value=payload, header event-id).get()
        a send fails: stop the batch here (that row is retried first next time)
    UPDATE outbox SET published_at = :now WHERE id IN (rows sent)
  COMMIT
```
- **At-least-once.** A crash after the sends but before COMMIT re-sends those rows, with the *same* event ids. Test: `OutboxPublisherTest.aCrashAfterSendingButBeforeCommitResendsTheSameEventIds`. Consumers dedupe by `event_id`.
- **Ordering.** `SKIP LOCKED` alone lets two instances publish different batches concurrently. Then a later event for user X can reach Kafka before an earlier one. The advisory lock lets exactly one instance publish at a time, so rows leave in `id` order. Test: `fourConcurrentPublishersSendEveryEventExactlyOnceAndInOrder` (300 rows, 4 publishers).
  - **Break-it:** without the lock, that test and the leader test failed on 3 of 3 runs.
- **Transaction-scoped lock** (`pg_try_advisory_xact_lock`), not session-scoped `pg_try_advisory_lock`. It is released at COMMIT or ROLLBACK, or when a crashed connection drops, so a pooled connection never keeps holding leadership.
- **Commit order and `id` order.** A BIGSERIAL is allocated at INSERT, not at COMMIT. A transaction that inserts id 10 but commits after id 11 has already been published can therefore be published out of order. For rewards events this is benign: per user, the wallet row lock serializes the writing transactions, so ids for one aggregate are committed in order. CDC (Debezium) reads the WAL in commit order and has no such gap. That is one reason it is the stretch variant.
- **Cleanup.** A nightly job deletes rows published more than 7 days ago. Unpublished rows are never deleted.
- **Lag metrics.** `rewards.outbox.unpublished` and `rewards.outbox.lag.seconds` (age of the oldest unpublished row).

## Coin expiry (FR-R6)
For each user with lots where `remaining > 0 AND expires_at <= now`, one transaction does the following:
1. Lock the wallet, then the due lots.
2. Post `EXPIRE` (debit `USER:x:COINS`, credit `SYS:EXPIRED`).
3. Zero the lots and decrement `available`.
4. Append a `rewards.coins.expired` outbox event.

- **Reserved coins are not expired.** Reserving moves coins out of `lot.remaining` into allocations. If a reservation is later released into a lot that has already expired, those coins are expired on the next run. Test: `reservedCoinsAreNotExpiredAndAReleaseAfterExpiryIsExpiredOnTheNextRun`.
- **Idempotency comes from row state, not the journal key.** The same lot can expire twice (in the release-after-expiry case), so `source_id` is unique per run (`expire:<uuidv7>`). A re-run is still a no-op, because `remaining > 0` is re-checked under the lot lock and zeroed in the same transaction. A wallet guard (`available >= n`, exactly one row updated) refuses to expire if invariant 3 is already broken.
  - **Break-it:** without the wallet and lot locks, 4 concurrent runs tried to expire the same coins. The guard aborted them and `concurrentExpiryRunsExpireEachCoinExactlyOnce` failed.

## Reservation sweeper (FR-R7)
The sweeper selects `RESERVED` reservations past `expires_at` without taking a lock. It then calls `ReservationService.expire(id)` for each, which works like release but ends in `EXPIRED`.

**Race with the saga's commit.** S11 exposed a real bug (fixed in `bb8e3c1`): commit decided on a status read *before* the wallet lock and posted REDEEM *before* its guarded transition. Now every status change re-reads the reservation under the wallet lock and transitions before posting. Tests:
- `commitRacingReleaseNeverLeavesTheLedgerAndWalletApart` (100 iterations) failed before the fix.
- `sweeperRacingTheSagaCommitAlwaysEndsInExactlyOneOutcome` (50 iterations).

## Reconciliation (invariants 2 and 3)
Nightly at 02:00 UTC, and on demand via `RewardsJobs.runReconciliation()`. Read-only. It reports users where:
- `available + reserved` ≠ the ledger balance of `USER:x:COINS`;
- `available` ≠ the sum of `remaining` across all lots, *including expired ones the expiry job hasn't reached*, because the wallet still counts those coins until then;
- `reserved` ≠ the sum of `RESERVED` reservations;

plus any journal whose debits ≠ credits.

Expired-but-unswept coins are reported separately (`rewards.reconciliation.expired_unswept`) and are not counted as a mismatch.

On a mismatch it logs at ERROR with sample users and sets the `rewards.reconciliation.mismatches` gauge. It **never auto-repairs**: a human decides which side is wrong (runbook). Test: `reconciliationDetectsADeliberatelyCorruptedWalletAndRaisesTheGauge`.

## Running several instances
Every job is safe to run on more than one instance:
- The publisher elects a leader with the advisory lock.
- Expiry and the sweeper make every change under row locks, guarded by row state.
- Reconciliation only reads.

So no ShedLock or Quartz is needed. The cost is duplicated scanning work, which is negligible here.

## Design choices and trade-offs
| Choice | Rejected | When the alternative wins |
|---|---|---|
| Polling publisher | CDC with Debezium | High volume, or a need for strict commit-order publishing and low latency. It costs Kafka Connect plus a replication slot to operate |
| Advisory-lock leader per batch | ShedLock table, or a leader elected through Kafka or ZooKeeper | ShedLock helps when many heterogeneous jobs need one owner. Here a single SQL call per batch suffices |
| Stop the batch at the first failed send | Skip the failed row and continue | Skipping would reorder events for that aggregate. Skipping only wins when events are independent and ordering doesn't matter |
| `OutboxSender` interface in commons | Kafka dependency in `platform-commons` | Keeps the library small and the publisher testable with a fake. Booking reuses it with its own sender |
| Report-only reconciliation | Auto-repair | Auto-repair can "fix" the wrong side and destroy the evidence. It only wins for drift that is mechanical and well understood |
| Per-run unique EXPIRE source id plus row-state idempotency | `source_id = lot_id` | That would be cleaner, but it cannot model the release-after-expiry case, where the same lot expires twice |
