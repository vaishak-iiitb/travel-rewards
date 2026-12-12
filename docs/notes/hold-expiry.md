# Hold expiry (S17)

A hold takes seats out of a fare bucket for 10 minutes; the saga can extend it once payment is in flight, up to a 15-minute hard cap (ADR-18). If nobody confirms or releases it, the seats must come back. S17 adds the job that does that, and tests for the two races it is involved in.

## What runs

`BookingJobs` schedules `HoldSweeper.sweep()` every `booking.hold.sweep-interval` (5 s). One sweep runs batches of `HoldService.expireDue(100)` until a batch comes back short or 20 batches have run. Each batch is one transaction:

```sql
UPDATE holds SET status = 'EXPIRED'
WHERE id IN (SELECT id FROM holds WHERE status = 'ACTIVE' AND expires_at <= :now
             ORDER BY expires_at LIMIT :limit FOR UPDATE SKIP LOCKED)
  AND status = 'ACTIVE'
RETURNING ...
```

In the same transaction, each returned hold's quantity is added back to its fare bucket. The status change and the seat restore commit together or not at all, so invariant 1 (`available + active + confirmed = total`) holds at every commit.

Metrics: `booking.holds.swept` (counter), `booking.holds.sweep.duration` (timer) and `booking.holds.active` (gauge). Setting `booking.jobs.enabled=false` turns the schedule off; the tests call the sweeper directly with a fake clock.

## The two races

**Sweeper against sweeper.** Several booking-service instances each run a sweeper. `FOR UPDATE SKIP LOCKED` hands each sweeper a disjoint set of rows. A row locked by one sweeper is skipped by the others, not waited on. The outer `status = 'ACTIVE'` is a second guard: if a row's status changed between the subselect and the update, the update leaves it alone. The test runs 8 sweepers behind a barrier over 600 due holds. Every hold is expired exactly once, and every bucket ends at exactly 30 seats.

**Expiry against confirm.** The saga confirms a hold after payment succeeds. The sweeper may be expiring that same hold. Both statements are single-row conditional UPDATEs on `holds`, and the row lock serializes them:
- If confirm runs first, the hold is CONFIRMED. The sweeper's `status = 'ACTIVE'` re-check then fails (or SKIP LOCKED skipped the row), and no seats are restored.
- If the sweeper runs first, the hold is EXPIRED and its seats are back. Confirm's `status = 'ACTIVE'` then fails and it returns false, and the saga compensates (refund or void, release coins).

To make both sides eligible, the test gives the confirming service a clock 1 ms before `expires_at` and the sweeper a clock 1 ms after it. That is what two instances with slightly different clocks look like. It runs 1000 iterations with a barrier of 2. Every iteration has exactly one outcome, and the invariant is checked every 100 iterations and at the end. One local run gave 995 confirmed and 5 expired. That split depends on thread scheduling and is not a measurement of anything; what matters is that both outcomes occurred.

## Break-it checks (done, then restored)

- Removing `status = 'ACTIVE'` from confirm: iteration 0 already ended with both CONFIRMED and EXPIRED. Confirm waited on the sweeper's row lock and then overwrote EXPIRED after the seats had been restored.
- A naive sweeper (no `FOR UPDATE SKIP LOCKED`, no outer status re-check): two sweepers restored the same hold, which pushed `seats_available` past `seats_total`. The bucket's CHECK constraint (`seats_available <= seats_total`) rejected the update. Without that CHECK, the double restore would have silently oversold the flight.

## Design choices and trade-offs

- **Polling sweeper instead of per-hold timers or Redis key expiry.** Postgres is the only source of truth for seats, so expiry is a query served by the partial index `idx_holds_expiry ON holds(expires_at) WHERE status = 'ACTIVE'` (V002). A crash loses nothing, because the next sweep finds what the last one missed. The cost is lag: seats return up to about 5 s after `expires_at`. That is acceptable because correctness never depends on the sweeper running on time.
- **Confirm checks `expires_at > now` itself.** A hold that is past its TTL but not yet swept cannot be confirmed. The sweeper's schedule therefore only affects when seats go back on sale, never whether a late payment can claim them. A confirm that arrives too late fails cleanly, and the saga compensates.
- **Batches of 100, up to 20 per run.** Short transactions keep row locks brief, so a confirm that collides with a sweep waits for at most one small batch. The cap stops a backlog (say, after an outage) from keeping one sweep running indefinitely; the next tick continues.
- **No leader election.** SKIP LOCKED makes concurrent sweepers safe and lets them share the work. The rewards outbox uses an advisory-lock leader because event order matters there. Expiring holds has no ordering requirement.
- **Clock skew between instances.** Each instance uses its own clock for `now`. The race test deliberately uses skewed clocks: the row lock, not the clocks, decides the outcome, so skew can move a hold's fate by a few milliseconds but can never give it two fates.
- **Failure handling.** If a sweep throws (database unavailable), the error is logged and the next tick retries. Nothing is half-applied, because each batch is one transaction.
