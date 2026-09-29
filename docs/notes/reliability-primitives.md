# Outbox, consumer dedupe, and API idempotency (S3)

Builds on the error-handling/correlation groundwork from S2. These three
primitives are what let every later session (Kafka consumer in S10, saga
steps in S19-22, create-booking API in S18) claim "at-least-once delivery,
exactly-once effect" instead of hoping nothing ever fails mid-flight.

## The dual-write problem, and why outbox fixes it
"Update the DB, then publish to Kafka" is two separate systems that cannot be
made atomic with each other - Kafka transactions only cover Kafka-to-Kafka,
not Kafka-to-Postgres, and 2PC/XA has poor Kafka support and blocks on
coordinator failure. If the process crashes between the DB commit and the
Kafka send, the event is lost. If it crashes after sending but before the DB
commit, a phantom event was published for state that doesn't exist.

`OutboxRepository.append` sidesteps this by writing the event as a normal row
in the *same* database, in the *same* transaction as the business write. Since
one Postgres transaction is atomic by definition, the event row and the
business row either both commit or both roll back - there is no window where
one happened and the other didn't. The `appendIsRolledBackWithTheSurroundingTransaction`
test proves this directly: append, then roll back the connection, then assert
the row is gone.

What this does *not* give you yet: nothing polls the table and actually sends
to Kafka. That's the S11 publisher's job (`FOR UPDATE SKIP LOCKED`, sync send,
mark `published_at`). Until then, `OutboxRepository` is provably correct but
inert - a deliberate split so each concern gets its own focused, testable
session.

## Consumer dedupe: `processed_messages`
Kafka is at-least-once by design (a consumer can be redelivered a message it
already processed, after a rebalance or a crash-before-commit). The fix
(ADR-14) is: in the *same* transaction as the business effect, do
`INSERT INTO processed_messages (consumer, message_id) VALUES (...) ON CONFLICT DO NOTHING`.
If 0 rows were inserted, this message was already handled - skip the effect
entirely. Because the dedupe-insert and the business effect commit together,
a crash between them cannot happen: either both happened (offset should be
committed) or neither did (offset should not be committed, message will be
redelivered and will dedupe cleanly next time).

Keyed by `(consumer, message_id)`, not just `message_id`, so two independent
consumer groups reading the same topic (e.g. rewards and analytics both
consuming `booking.events.v1` in the future) don't fight over the same dedupe
history.

## API idempotency: the 6-rule state machine
`IdempotencyService.begin` implements ADR-20 exactly:

| # | Situation | Outcome |
|---|---|---|
| 1 | No existing row for `(scope, idemKey)` | `Proceed` - run the business logic, then call `complete` |
| 2 | Existing row, different `request_hash` | `PayloadMismatch` - checked *before* status, so a bad retry against an in-flight request still gets 422, not 409 |
| 3 | Existing row, same hash, `status = IN_PROGRESS` | `InProgress` - 409, tell the caller to wait/retry later |
| 4 | Existing row, same hash, `status = COMPLETED` | `Replay(responseStatus, responseBodyJson)` - send back the exact stored response, do not re-run anything |

The insert-then-maybe-select is two statements, not one atomic statement, but
correctness doesn't depend on that: the `PRIMARY KEY (scope, idem_key)`
constraint guarantees at most one caller ever wins the insert for a given key,
so at most one caller ever gets `Proceed`. Every other concurrent caller
necessarily observes the winner's row (as `IN_PROGRESS`, then later
`COMPLETED`) - `concurrentBeginForTheSameKeyOnlyLetsOneCallerProceed` proves
this with 20 threads racing on a `CyclicBarrier`.

`RequestHasher` canonicalizes JSON (sorted object keys, sorted map entries)
before SHA-256 hashing, so `{"a":1,"b":2}` and `{"b":2,"a":1}` hash identically
- the hash should reflect payload *meaning*, not incidental key ordering from
whatever serialized the request.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Event delivery | Outbox table + poller (S11) | Dual write, Kafka transactions, 2PC | Kafka transactions win if you truly only move data Kafka-to-Kafka; 2PC wins if your infra already has a real distributed transaction coordinator you trust |
| Consumer dedupe | `processed_messages` table in same tx | In-memory/Redis dedupe cache | Redis wins on raw throughput if you can tolerate occasionally reprocessing a message after a cache eviction/restart - we can't (money/coins) |
| API idempotency store | Postgres table + unique constraint | Redis with TTL | Redis wins for very high QPS idempotency checks where losing a key under memory pressure is acceptable; here we want it durable and consistent with the same transaction as `complete()` |
| Hashing | Canonical-JSON SHA-256 | Hash of raw request bytes | Raw bytes is simpler but would treat `{"a":1,"b":2}` and `{"b":2,"a":1}` as different payloads, which is wrong from the client's point of view |
