# Runbook

How to diagnose and resolve each alert in `ops/prometheus/alerts.yml`, plus the DLQ and rate-limit procedures. Everything runs locally and is simulated; the procedures are written as they would be for production.

**General rules:**
- Find the scope first (one booking, one user, everything). Check the dashboards (`make obs-up`: Grafana http://localhost:3000, folder "Travel Rewards") and the logs (`SPRING_PROFILES_ACTIVE=json-logs`, then filter by `correlationId`, `bookingId`, `sagaId` or `userId`).
- **Never edit the ledger.** It is append-only: a correction is a new, balanced journal. Never decrement `fare_buckets.seats_available` or flip a booking status by hand. Every state change goes through the service, so its invariants and events stay intact.
- Every retry and compensation is idempotent by design, so resuming or replaying is safe. Deleting is not.

Connect to the local databases:
```bash
docker exec -it tr-postgres psql -U postgres -d booking_db   # or rewards_db, payment_db
```

## SagaStuck: `max(booking_saga_stuck) > 0` for 5 min

**Meaning:** an unfinished saga whose booking is older than 15 minutes (`booking.saga.stuck-after`). Every path before the pivot ends within the hold's 15-minute hard cap, so a stuck saga is almost always **after the pivot**: ticketed, then retrying COMMIT_COINS or CAPTURE_PAYMENT.

**Diagnose:**
```sql
SELECT s.id, s.booking_id, s.state, s.attempt, s.next_retry_at, b.created_at
FROM saga_instances s JOIN bookings b ON b.id = s.booking_id
WHERE s.state NOT IN ('CONFIRMED', 'COMPENSATED', 'CANCELLED') AND b.created_at < now() - interval '15 min'
ORDER BY b.created_at;

SELECT step, direction, outcome, detail, at FROM saga_step_log WHERE saga_id = :saga ORDER BY at;
```
The latest `saga_step_log` rows (`outcome` RETRYING or FAILED, with `detail`) say why it is not moving. `GET /api/bookings/{id}` shows the same timeline to the booking's owner. `state` is the last milestone reached; for example, `TICKETED` means the pivot passed and COMMIT_COINS is next.

**Common causes:**

| `saga_step_log.detail` | Cause | Action |
|---|---|---|
| `rewards ... circuit open`, timeouts, 5xx | rewards is down or slow | Fix rewards. The saga resumes on its own: the backoff is capped at 5 min |
| `payment ...` timeouts, 5xx | payment is down or slow (check `/admin/chaos` locally) | Fix payment. The saga resumes |
| 409 `RESERVATION_EXPIRED` on COMMIT_COINS | rewards was unavailable for longer than the reservation TTL (3600 s) after the ticket | A **business decision**: re-create or extend the reservation in rewards, or write the coins off with a balanced journal. The next retry then passes. Do not re-reserve without checking the user's balance |
| 409 `AUTHORIZATION_EXPIRED` on CAPTURE_PAYMENT | payment was unavailable for longer than the authorization lifetime (7 days) | Re-authorize with the payments team, or write it off. Same pattern |

**Never** move a saga past the pivot back into compensation by hand. The ticket exists, and undoing it is a cancellation flow, which is not built (S27).

## ReconciliationMismatch: `max(rewards_reconciliation_mismatches) > 0`

**Meaning:** the nightly job (`rewards.jobs.reconciliation-cron`, 02:00 UTC) found a user whose wallet cache disagrees with the ledger, the lots or the reservations, or a journal that does not balance. The job reports and never repairs.

**Diagnose:** the job logs one ERROR line, `RECONCILIATION MISMATCH: ledger=.. lots=.. reservations=.. unbalancedJournals=.. (sample users: ..)`. For a sample user:
```sql
-- wallet vs ledger (liability: credits - debits)
SELECT w.available, w.reserved,
       (SELECT COALESCE(SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END), 0)
        FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id
        WHERE a.code = 'USER:' || :user || ':COINS') AS ledger_balance
FROM coin_wallets w WHERE w.user_id = :user;
-- wallet vs lots
SELECT SUM(remaining) FROM coin_lots WHERE user_id = :user;
-- wallet vs reservations
SELECT SUM(amount) FROM coin_reservations WHERE user_id = :user AND status = 'RESERVED';
```
(Columns as in rewards V002.)

**Act:**
1. Stop and think before writing anything. A mismatch means a code path changed one side without the other, so find that path, from the user's recent journals and `earn_decisions`, before fixing the data.
2. `expired_unswept` alone (gauge `rewards.reconciliation.expired_unswept`) is not a mismatch. It counts coins the expiry job has not reached yet, and it clears on the next run.
3. If the ledger is right and the cache is wrong, rebuild the cache from the ledger in one transaction under the wallet lock, with a write-up. If the ledger is wrong, post a balanced correcting journal with a `source_type` that names the incident. Never update or delete entries.

## PaymentReconciliationMismatch: `max(booking_reconciliation_payment_mismatches) > 0`
**Meaning:** at the last nightly run (02:15 UTC, `booking.reconciliation.cron`), a booking that ended in the last 25 h has a payment that disagrees with it:
- a CONFIRMED booking whose payment is not CAPTURED;
- a FAILED booking whose payment is still AUTHORIZED or CAPTURED (an orphan, invariant 5).

The job is report-only; nothing has been changed.

**Check:** the WARN lines `payment reconciliation: booking <id> is <status> but its payment is <status>`. Then:
- `GET /payments/by-reference/<booking id>` on the payment simulator;
- `SELECT * FROM saga_step_log WHERE saga_id = (SELECT id FROM saga_instances WHERE booking_id = '<id>') ORDER BY id;` in booking_db.

**Act:**
- **FAILED with AUTHORIZED:** void it (`POST /payments/void-by-reference` with a fresh Idempotency-Key). Compensation should have done this, so find out why it didn't.
- **FAILED with CAPTURED:** refund it.
- **CONFIRMED but not CAPTURED:** the saga should still be retrying capture (see SagaStuck).

`booking_reconciliation_payment_unchecked > 0` means the gateway could not be asked; those bookings are looked at again on the next run. Separately, `payment_authorizations_expired_uncaptured > 0` counts authorizations that lapsed without a capture or void, whether or not a booking owns them.

## OutboxLagHigh: oldest unpublished outbox row older than 60 s

**Meaning:** events are written but not reaching Kafka. The data is safe in the outbox table, but downstream consumers fall behind.

**Diagnose:**
- Is Kafka up? Check `docker ps`, Kafka UI at http://localhost:8090, and the service logs for producer errors.
- Is the publisher running? There is one leader per service, taken with an advisory lock. Look at `booking_outbox_unpublished` or `rewards_outbox_unpublished`, and the publisher log lines.
- Look at the oldest stuck row: `SELECT id, topic, created_at FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT 10;`. The publisher stops at the first failed send to keep the order, so a single poison row (for example, an oversized message) blocks everything behind it.

**Act:** restore Kafka, and the publisher drains on its own (oldest first, at-least-once). Do not delete outbox rows: consumers dedupe by `event_id`, so a resend is harmless, but a deleted event is lost.

## ConsumerLagHigh: rewards consumer lag > 1000 records

**Meaning:** spend events are arriving faster than rewards earns coins, or the consumer is stuck.

**Diagnose:**
- Consumer group `rewards-service` in Kafka UI: is the lag growing on one partition or on all of them?
- Rewards logs: database errors? A database outage can make each attempt block for Hikari's 30 s timeout and trigger rebalances (docs/notes/consumer-reliability.md).
- Retry topics: `card.transactions.retry.5s` and `.retry.1m` filling up means events are failing and being retried.

**Act:** fix the database or rewards. Lag on all partitions under normal load means capacity: scale consumer concurrency (`rewards.consumer.main-concurrency`) up to the partition count (6), or add instances. One instance measured 328 events/s on a laptop (docs/benchmarks.md). Never skip offsets: every card event matters for the ledger.

## HighErrorRate: 5xx ratio high on a service

Check the RED panels in Grafana for the endpoint and the status, then the logs filtered by `correlationId`. 5xx answers are `INTERNAL_ERROR` problem+json, and the server log carries the stack trace. Common causes: the database is down (health DOWN), or a downstream service is unavailable (booking returns 202 anyway and the saga retries; only the synchronous paths fail).

## DLQ: card events in `card.transactions.dlq`

**Meaning:** an event failed every retry hop (4 by default), or was poison: invalid JSON or schema, an unknown type, or an illegal transition.

**Diagnose:** in Kafka UI, open the DLQ record and read its headers:
- `x-error-reason`: `OUT_OF_ORDER`, `TRANSIENT`, `ILLEGAL_TRANSITION` or `POISON`;
- `x-error-message`, `x-failed-at` and `x-stacktrace`;
- `x-original-topic` and offset.

**Act:**
- `TRANSIENT` or `OUT_OF_ORDER`: fix the cause (for example, the database), then run `make replay-dlq`. It replays a snapshot of the DLQ to the original topic, and is safe to repeat because the consumer is idempotent. Records that fail again return to the DLQ.
- `ILLEGAL_TRANSITION`: the sequence was impossible, for example REFUNDED after REVERSED. Check with the event's producer. Replay only once the producer has fixed or re-sent the events.
- `POISON`: the producer sent something invalid. Replaying the same bytes cannot help. Fix the producer and have it re-send.

## Rate limiting: users report 429 or 503

- **429 `RATE_LIMITED` with `Retry-After`:** working as intended. Check `ratelimit_decisions_total{result="limited"}` by rule. Sustained 429s for legitimate traffic mean the limit is wrong: raise `<service>.ratelimit.<rule>.burst|per-minute` and restart.
- **503 `RATE_LIMITER_UNAVAILABLE` on login or register:** Redis is down, and those two rules fail closed on purpose (ADR-22). Restore Redis. Every other endpoint keeps working, without limits, while it is down. The `ratelimit_decisions_total{result="error"}` counter and a WARN per decision confirm it.

## Hold expiry and seats

Seats return within one sweeper interval (5 s) after a hold's `expires_at`. To check the inventory invariant for a bucket:
```sql
SELECT f.seats_total - f.seats_available AS taken,
       (SELECT COALESCE(SUM(quantity), 0) FROM holds h
        WHERE h.fare_bucket_id = f.id AND h.status IN ('ACTIVE', 'CONFIRMED')) AS held
FROM fare_buckets f WHERE f.id = :bucket;
```
`taken` must equal `held`. A mismatch is an inventory bug: stop sales on that flight and investigate. Do not "fix" the counter.
