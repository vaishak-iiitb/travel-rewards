# S22: finishing the saga, and surviving crashes

S22 adds the last two steps (commit coins, capture payment) and the outcome events. It also wires the saga into the running service. A booking now goes from the 202 to `CONFIRMED` or `FAILED` by itself, and a crash at any point only delays it.

## How a saga is driven in the service

| Who | When | What |
|---|---|---|
| `SagaKickoff` | right after `POST /api/bookings` commits | runs the new saga on a small bounded pool (4 threads, queue 256) until it waits or ends |
| `SagaRunner` (in `BookingJobs`) | every `booking.saga.run-interval` (1 s) | picks up to 50 due sagas (`next_retry_at <= now`, not terminal) and drives each one |
| `OutboxPublisher` (in `BookingJobs`) | every 500 ms | sends `booking.events.v1` rows to Kafka (shared commons publisher, advisory-lock leader) |

The kick-off is only a shortcut. If its pool is full, the kick-off thread dies, or the pod is killed after the 202, the saga row is already due and the runner takes it within a second. Several instances can run the runner at once. The claim (a version bump plus a lease on `next_retry_at`, S19) lets exactly one worker run a given step, and the others skip it.

## Crash consistency

A worker can die at three points in a step:

1. **After the claim, before the step does anything.** The lease (30 s) keeps everyone else away. Then `next_retry_at` passes, the runner claims the saga again and runs the step for the first time.
2. **After the step's effect, before the record.** This is the dangerous one: the step ran, but the database does not know it. The next worker runs it **again**, so every step must be idempotent:
   - Hold: `HoldService.create` is idempotent per booking.
   - Coins and payment: the same `saga-<id>-<op>` key on every attempt, and rewards and payment are idempotent per `booking_ref` / `merchant_ref`.
   - Ticket: the pivot checks for an existing PNR first (`SELECT ... FOR UPDATE`).
   - Commit and capture: rewards and payment treat a second commit or capture as a no-op.
3. **During the record transaction.** It rolls back, which is the same as case 2.

`SagaRecoveryTest` checks both ends of the window for every forward step: an `Error` thrown before, and after, the real step's effect. The orchestrator catches only `RuntimeException`, so the `Error` leaves `advance` after the claim committed and before the record. That is what a killed JVM leaves behind. The test then confirms nobody takes the saga over while it is leased, moves the clock past the lease and runs the runner. Every booking must end `CONFIRMED` with a ticket, coins committed, the payment captured and one `booking.confirmed` event. Across the six sagas there must be exactly one reservation, commit, authorization and capture effect each. The same is checked for crashes while compensating (a declined payment): the booking ends `FAILED`, with coins released, seats back and one `booking.failed` event.

**Break-it:** without the pivot's "PNR already there" check, a crash right after ticketing made the rerun fail its `confirm` (the hold was already CONFIRMED). That is a pivot failure, so the saga **compensated a ticketed booking**: the test saw `COMPENSATED` instead of `CONFIRMED`. Restored.

## After the pivot: retry, never undo

Steps after the ticket are RETRIABLE. A timeout or a 5xx is a `Retry`. A 4xx is a `Failed`, which after the pivot also just schedules another try (S19's transition table has no FAILED edge there). Backoff is exponential with equal jitter, capped at 5 minutes. The booking stays `PENDING`, with its PNR, until both effects happened, so **`CONFIRMED` means ticketed, coins committed and money captured**. The test runs capture through 8 timeouts and a 409 (more than the pre-pivot retry budget, 3 in the test and 5 in the service) and checks that the saga never turns toward compensation and that capture happened once.

**Break-it:** letting a post-pivot `Failed` start compensation made both post-pivot tests fail ("No saga transition from COINS_COMMITTED on FAILED"). Restored.

### What retrying cannot fix

- **The coin reservation expired before COMMIT_COINS.** Reservations live 3600 s (the maximum rewards allows). If rewards is down for longer than that after the ticket, commit gets 409 `RESERVATION_EXPIRED` on every try. The saga does not re-reserve on its own: the user may have spent those coins meanwhile, so a new reservation could fail anyway, and quietly charging cash instead would be a business decision nobody has made. The saga keeps retrying (cheaply, every 5 min) and shows up in **`booking.saga.stuck`**. An operator resolves it, by extending or re-creating the reservation in rewards or by writing the coins off, and the next retry passes. The test covers exactly this.
- **The authorization expired before capture.** The simulator holds an authorization for 7 days, so this needs a week-long payment outage. It goes the same way (409 `AUTHORIZATION_EXPIRED` -> stuck -> operator).

`booking.saga.stuck` is a gauge: unfinished sagas whose booking is older than `booking.saga.stuck-after` (15 min). Every path before the pivot ends within the hold's 15-minute hard cap, so a non-zero value always means "needs a human or an outage is ongoing". Alert on `> 0` for 5 minutes.

## Outcome events

When the record transaction moves a saga to `CONFIRMED` or `COMPENSATED`, it also:
- flips the booking out of `PENDING` (`finishBooking`, guarded by `status = 'PENDING'`);
- only if that flip happened, appends `booking.confirmed` or `booking.failed` to the outbox through `SagaFinishListener` (`BookingEvents`).

The outcome and its event therefore commit together or not at all, and a booking produces at most one outcome event: the version-guarded record lets only one worker record the terminal state, and the PENDING guard is a second line of defence. Kafka delivery is still **at-least-once**: the publisher can resend a row after a crash between send and commit. Consumers must dedupe by `event_id`, which gives an exactly-once *effect*, not exactly-once delivery. The concurrent test runs 20 threads of the runner over 20 sagas and finds one event per booking.

## Design choices and trade-offs

- **Database-driven recovery, not an in-memory workflow.** Any instance can continue any saga, with no sticky routing and no state to drain on deploy. The cost is a poll every second (an indexed query over unfinished sagas) and up to one lease (30 s) of delay after a crash. A shorter lease recovers sooner but risks taking over a slow but live worker, which is safe (steps are idempotent) but wasteful.
- **A kick-off pool and a runner, rather than a runner alone.** Without the kick-off, the happy path would wait up to one runner tick (1 s) before its first step. The pool is bounded and refuses instead of queueing without limit, because the runner is the real safety net.
- **The event is written in the record transaction, not after it.** Writing it after commit would lose the event if the worker crashed in between, and the booking would be confirmed silently. Writing it before the step would announce outcomes that never happened.
- **Stuck sagas are surfaced, not "fixed" automatically.** An automatic re-reservation or a fallback to cash would change what the customer pays without anyone deciding it. A gauge plus a runbook keeps that decision with people. It also leaves invariant 5 intact: a ticketed booking with uncommitted coins is a visible, counted exception, not a silent orphan.
- **Fakes for rewards and payment in these tests.** They make crash points and outages scriptable and deterministic. S23's e2e suite runs the real services with the payment simulator's chaos knobs.
- **The Kafka sender is copied from rewards-service** (one class) rather than moved into commons. Moving it would make every commons user depend on spring-kafka.
