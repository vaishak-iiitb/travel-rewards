# S35: System design rehearsals

There are ten designs. Each one covers requirements, estimation, API, data model, scaling and failures, plus three follow-ups, for 30 questions in all.

**About the estimates.** They are *back-of-envelope assumptions* made for the exercise. They are not measurements, and they are not numbers from this project. The only measured numbers I quote are the ones in `docs/benchmarks.md`, and they are labelled as such.

How to run any design (about 45 min):
1. Clarify the requirements (about 5 min).
2. Estimate (2 min).
3. Define the API (5 min).
4. Sketch the data model (5 min).
5. Draw the high-level diagram (10 min).
6. Deep-dive on the hardest part (10 min).
7. Cover failures and scaling (8 min).

Always say where the invariant lives.

---

## 1. Rewards platform (card spend → points)

- **Requirements.**
  - Earn points on card transactions, using configurable rules and caps.
  - Clawback on refunds.
  - Expiry.
  - Redeem points.
  - An audit trail.
  - Non-functional: never double-credit, balances exact, events may arrive out of order or duplicated.
- **Estimate (assumed).** 10M cards × 2 transactions a day ≈ 230 events/s on average, with a peak of about 5× ≈ 1.2k/s. Ledger entries ≈ 2-3 per event.
- **API.**
  - `GET /wallet`, `GET /transactions?cursor=`, `GET /ledger?cursor=`.
  - Internal: `POST /reservations` (Idempotency-Key), `/commit`, `/release`.
- **Data.**
  - `card_transactions` (state machine, unique external id);
  - `ledger_journals` and `ledger_entries` (append-only, unique source);
  - `coin_wallets` (cached balance);
  - `coin_lots` (expiry);
  - `coin_reservations`;
  - `reward_rules`;
  - `reward_cap_usage`.
- **Scaling.**
  - Kafka keyed by card for per-card order.
  - Consumers dedupe in the same transaction as the effect.
  - Shard by `user_id` when one Postgres can no longer keep up.
- **Failures.** Duplicates (dedupe), out-of-order events (state machine plus a retry topic), poison records (DLQ plus replay), and the publisher (outbox).
- **This project is the reference implementation.** It measured 10,000 events in 30.53 s (about 328/s) on one laptop.
- **Follow-ups.**
  1. *Refund before the authorization arrives?* OUT_OF_ORDER goes to a retry topic until the authorization lands, then to the DLQ if it never does.
  2. *Clawback larger than the balance?* Take min(requested, available) and record the shortfall as a receivable. Never go negative.
  3. *Breakage accounting?* Expired coins move out of the user's liability account into a system account through a journal, so the outstanding liability and the breakage are both reportable. Here, expiry posts an EXPIRE journal (debit `USER:x:COINS`, credit the contra account `SYS:EXPIRED`) in `CoinExpiryService`.

## 2. Flight booking system

- **Requirements.** Search, hold seats, pay, issue a ticket, never oversell, and a hold must expire.
- **Estimate (assumed).**
  - Search is around 100× more frequent than booking. That makes caching mandatory, and availability in search results advisory.
- **API.** `GET /flights?from&to&date`, `POST /bookings` (202 plus Location, Idempotency-Key), `GET /bookings/{id}`.
- **Data.**
  - `flight_instances`;
  - `fare_buckets` (counter, `CHECK >= 0`);
  - `holds` (expires_at, unique per booking);
  - `bookings`;
  - `saga_instances`;
  - `tickets`.
- **Hard part.** Seat contention, plus a payment that spans services. Use a conditional decrement and an orchestrated saga whose pivot is ticketing.
- **Scaling.**
  - Cache search with a TTL and jitter.
  - Split hot buckets into sub-counters.
  - The saga runners are stateless, because the state is in the DB.
  - Measured here: cached search p95 of 2.5-3 ms up to 2,000 requests/s, and a server-side saga p95 of 178 ms at 40 bookings/s. Saturation came from the connection pool.
- **Follow-ups.**
  1. *A hold expires mid-payment?* Extend it before authorizing. The confirm checks `expires_at` under the lock; otherwise, compensate.
  2. *Overbooking on purpose?* Allow `seats_available` to go to -k for buckets with a forecast no-show rate. That changes the invariant, so make it explicit per bucket.
  3. *Seat maps?* Add seat rows for the cabins with assignment, and keep the counter as a fast pre-check.

## 3. Payment gateway

- **Requirements.**
  - Authorize, capture, void, refund.
  - Idempotent.
  - Webhooks to merchants.
  - Never charge twice.
  - Auditability.
- **Estimate (assumed).** 2k TPS at peak; p99 under 500 ms excluding the network.
- **API.** `POST /payments` (authorize, with Idempotency-Key), `/payments/{id}/capture`, `/void`, `/refunds`. Webhooks are signed (HMAC) and carry an event id.
- **Data.**
  - `payments` (a state machine);
  - `payment_events` (append-only);
  - `idempotency_keys`;
  - an outbox for webhooks.
- **Hard part.** The acquirer times out. Mark the payment UNKNOWN, query the acquirer, and reconcile against the settlement files. Never re-send a charge with a new id.
- **Scaling.** Partition by merchant. Use a separate webhook delivery fleet with per-merchant queues and backoff.
- **Failures.**
  - Duplicate requests: idempotency keys.
  - Webhook receivers down: retries with backoff, then a dead letter plus a dashboard for redelivery.
- **This project's simulator** models this and injects chaos (`/admin/chaos`). It is not a real gateway and not PCI.
- **Follow-ups.**
  1. *Idempotency key scope?* Per merchant per operation, with a request hash to detect a reused key.
  2. *Partial capture?* Keep `captured_amount` against `authorized_amount`, with `CHECK captured <= authorized`.
  3. *Chargebacks?* A separate dispute lifecycle with its own ledger journals; it never mutates the original payment.

## 4. Rate limiter

- **Requirements.** Per-user and per-IP limits, distributed, low latency, with a configurable policy for failing open or closed.
- **Algorithms.** Token bucket (bursts allowed), sliding-window log (exact, memory-heavy), sliding-window counter (approximate, cheap), leaky bucket (smooth).
- **Design.**
  - A Redis Lua script does an atomic refill and take per key. Return `remaining` and `retry_after`, and send 429 with `Retry-After`.
  - Key on a trusted identity: the user id, or an IP set by the edge, never a client header.
- **Scaling.** Shard Redis by key. Add a local pre-limiter so a hot key doesn't hit Redis on every request.
- **In this project:** `commons/ratelimit` and `token_bucket.lua`. Login fails closed, search fails open. The X-Forwarded-For spoof was found and fixed at the edge.
- **Follow-ups.**
  1. *Redis down?* Decide per route by the cost of being wrong (see ADR-22).
  2. *Clock skew between instances?* Use Redis `TIME` inside the script, so there is one clock.
  3. *Fairness among many keys?* Add a global limit and a per-key limit. Weighted tokens handle expensive endpoints.

## 5. Notification system

- **Requirements.** Email, SMS and push. Templates, user preferences, retries, deduplication, rate limits per user, and priorities (OTP before marketing).
- **Design.**
  - Producers emit events.
  - A notification service resolves preferences and templates, then enqueues one message per channel on priority queues.
  - Per-channel workers call the providers with idempotency keys.
  - Delivery status is tracked and fed back by the providers' webhooks.
- **Data.** `notifications(id, user, channel, template, status, dedupe_key UNIQUE)`, `preferences`, `templates`.
- **Failures.**
  - Provider outage: a breaker plus failover to a second provider.
  - Duplicate events: `dedupe_key`.
  - Poison templates: DLQ.
- **Follow-ups.**
  1. *Exactly once?* No. Dedupe at our side; the provider may still double-deliver, which is acceptable for most channels.
  2. *Quiet hours and time zones?* Use a schedule-at column and a delay queue.
  3. *Bulk campaigns not starving OTPs?* Separate queues and worker pools per priority.

## 6. Idempotent API

- **Requirements.** POSTs that are safe to retry, concurrent duplicates, and detection of key reuse.
- **Design** (Stripe-style; `commons/idempotency` here).
  - Table `(scope, key) PK, request_hash, status IN_PROGRESS|COMPLETED, response`.
  - Insert IN_PROGRESS, then run the effect, storing the response *in the same transaction* as the effect.
  - Replay: return the stored response.
  - Status codes: IN_PROGRESS gives 409; a different hash gives 422.
- **Follow-ups.**
  1. *Store errors?* Store 5xx-after-effect-started; don't store business 4xx (a choice, defended in `docs/notes/api-idempotency.md`).
  2. *TTL?* Longer than any client retry horizon, for example 24 h to 7 d.
  3. *The effect is in another service?* Propagate a derived key downstream (`saga-<id>-<op>`).

## 7. Distributed job scheduler

- **Requirements.** Cron and one-shot jobs, at-least-once execution, no duplicate concurrent runs, visibility.
- **Design.**
  - Table `jobs(id, next_run_at, lease_until, version, status)`.
  - Workers claim with `UPDATE ... WHERE next_run_at <= now ... FOR UPDATE SKIP LOCKED` (or a version CAS), then set the lease.
  - The job itself must be idempotent.
  - A heartbeat extends the lease, and an expired lease is reclaimed.
- **In this project:** saga claims (version plus lease via `next_retry_at`), the `HoldSweeper` (SKIP LOCKED), and the outbox leader (advisory lock).
- **Follow-ups.**
  1. *A worker paused past its lease?* Fencing: the version-guarded write fails.
  2. *A million jobs due at midnight?* Jitter `next_run_at`, bound the batch size, and index the partial `WHERE status='PENDING'`.
  3. *Ordered jobs per entity?* A single claim per entity key, or a partitioned queue.

## 8. Ledger

- **Requirements.** Double entry, immutable, balanced, queryable balances, idempotent posting, and reconciliation.
- **Data.**
  - `accounts(type)`;
  - `journals(source_type, source_id UNIQUE)`;
  - `entries(journal, account, direction, amount > 0)`;
  - triggers that forbid UPDATE and DELETE;
  - a cached balance per account, updated in the same transaction.
- **Rules.** Each journal balances (debits = credits) and is validated before insert. Corrections are reversing journals.
- **Scaling.** Partition entries by time. Use balance snapshots plus deltas. Shard by account owner, and handle system accounts per shard.
- **Follow-ups.**
  1. *Why double entry for coins?* Every coin has a source and a destination, so liability, expense and breakage are reportable, and drift is detectable.
  2. *Fixing a wrong posting?* Post a reversing journal plus the correct one. Never edit.
  3. *Hot system account?* Split it into N sub-accounts and sum them for reporting.

## 9. Seat-reservation system (concerts, cinema)

- **Requirements.** Specific seats, holds while paying, fairness at on-sale spikes, no double sale.
- **Design.**
  - `seats(event, seat_no, status, hold_id, version)`.
  - Hold with `UPDATE ... WHERE status='FREE'` for each seat in one transaction, in a fixed order to avoid deadlocks.
  - Holds carry a TTL, with a sweeper.
  - A virtual waiting room (a queue with admission tokens) absorbs on-sale spikes.
- **Contrast** with fare buckets here: specific seats need rows, while fungible seats can be counters (ADR-17).
- **Follow-ups.**
  1. *Ten thousand users for one seat?* The waiting room plus fast failure. Don't let them all reach the DB.
  2. *Bots?* Rate limits, CAPTCHAs on admission, per-account purchase caps.
  3. *A partial hold failure for a group?* All-or-nothing in one transaction.

## 10. URL shortener (warm-up)

- **Requirements.** Shorten, redirect, optional custom alias, analytics.
- **Estimate (assumed).** 100M URLs; reads around 100× writes.
- **Design.**
  - A base62 id from a sequence (or from a pre-allocated id range per node); a custom alias uses a unique constraint.
  - Redirects are served from a cache or CDN. Use 301 if the link is cacheable, 302 if you need analytics.
  - Click analytics are written asynchronously through a log.
- **Follow-ups.**
  1. *Hash or counter?* A counter has no collisions but is guessable. A hash needs collision handling.
  2. *Hot links?* CDN plus a local cache.
  3. *Deletion and abuse?* A tombstone plus a blocklist check on redirect.
