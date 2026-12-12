# Sagas: theory and this orchestrator (S19)

A booking touches three databases: seats in booking_db, coins in rewards_db and the card authorization in payment_db. No single transaction can span them. S19 builds the part that makes the three changes behave as one unit anyway: a saga orchestrator driven from `saga_instances`. Its steps are fakes for now; the real ones, calling rewards and the payment simulator, arrive in S20-S21.

## Why a saga, and why orchestrated

| Option | What it gives | Why not here |
|---|---|---|
| **2PC / XA** | Atomic commit across resources | Participants hold locks until the coordinator decides. A slow or dead coordinator blocks them. Not available over REST or Kafka, and Postgres prepared transactions are a footgun for application code. |
| **TCC for everything** | Try (reserve), then Confirm or Cancel; strong isolation for the reserved resource | Every participant needs three operations. We use TCC semantics where the domain already has them (coins: reserve/commit/release; card: authorize/capture/void), inside a saga. |
| **Choreography** (each service reacts to the previous one's event) | No central coordinator; loose coupling | The flow exists only implicitly across services. Compensation order and "where is booking X stuck?" become archaeology. |
| **Orchestration** (chosen, ADR-15) | The flow is written in one place, persisted, observable and testable | The orchestrator is central, and it must not become a god class: steps are separate objects behind `SagaStep`. |

A saga gives up the I in ACID. Each step commits locally, and other transactions can see the intermediate states. What it keeps is atomicity of *effect*: every saga ends with all of its steps done, or with every done step compensated. This is invariant 5.

## Step taxonomy

| # | Step | Kind | Forward | Compensation |
|---|---|---|---|---|
| 1 | HOLD_INVENTORY | compensable | conditional decrement + hold row | release hold |
| 2 | RESERVE_COINS (skipped if 0 coins) | compensable | rewards reserve | release |
| 3 | AUTHORIZE_PAYMENT (skipped if 0 cash) | compensable | payment authorize | void |
| 4 | ISSUE_TICKET | **pivot** | confirm hold (`WHERE status='ACTIVE'`), PNR and ticket rows | none |
| 5 | COMMIT_COINS | retriable | rewards commit | n/a |
| 6 | CAPTURE_PAYMENT | retriable | payment capture | n/a |

- **Compensable** steps can be undone, and they are if anything fails before the pivot.
- The **pivot** is the point of no return. Before it, cancelling is cheap; after it, the customer holds a ticket and the saga can only go forward.
- **Retriable** steps come after the pivot. They are idempotent and are retried until they succeed. Each one is the confirm half of a reservation made earlier, which is what makes success eventually certain. Coins reserved before the pivot are committed after it, and an authorized card is captured.

ADR-15 also lists "create booking" (S18's request) and "mark CONFIRMED". Neither is a step here. The booking row is written with the saga row, and the booking's final status is written in the same transaction that moves the saga to a terminal state.

## States and transitions

The forward states name how far the saga has come, and therefore which step runs next: STARTED, INVENTORY_HELD, COINS_RESERVED, PAYMENT_AUTHORIZED, TICKETED, COINS_COMMITTED, CONFIRMED. A skipped step still moves the state on, so COINS_RESERVED means "past the coins step".

The compensating states run in reverse: COMPENSATING_PAYMENT, COMPENSATING_COINS, COMPENSATING_INVENTORY, then COMPENSATED.

`SagaTransitions.next(state, event)` is a pure function and is table-tested over every pair. It knows three events:
- **DONE** moves forward to the next state, or, while compensating, to the next compensation back.
- **FAILED** is a definitive "did not happen": a decline, a sell-out, not enough coins. Before or at the pivot, it starts compensating from the *previous* compensable step, because this step had no effect. After the pivot it is illegal.
- **EXHAUSTED** means retries ran out and the outcome is unknown, as after a timeout. It applies to compensable steps only, and it starts compensating *from this step*, because it might have happened (ADR-16). This is why compensations must succeed even when the forward action never ran. The payment side already does: void-by-reference on a payment that was never authorized returns success and leaves a tombstone, so a late authorization is refused (S14). **The rewards side does not yet.** Release needs the reservation id, which the saga lacks if the reserve call timed out. Releasing an unknown id is a 404, and releasing an EXPIRED reservation is a 409. S20 adds release by `booking_ref` and treats EXPIRED as already released.

Anything the table does not allow does not change state: the orchestrator retries the step instead. That covers a failure after the pivot, a failed compensation, and an exception thrown by a step. The retry delay follows `SagaBackoff`: 1 s doubling, capped, with equal jitter (half fixed, half random). Pre-pivot steps get 3 attempts before EXHAUSTED. After the pivot and while compensating, there is no limit.

The database enforces the state list with `saga_state_known` (V005), and a test checks that the enum and the CHECK constraint agree. `FAILED`, which the original index named, is not a saga state: a failed booking's saga ends COMPENSATED.

## One step, three short transactions

`SagaOrchestrator.advance(sagaId)`:

1. **Claim.** `UPDATE saga_instances SET version = version + 1, next_retry_at = now + lease WHERE id = ? AND version = ? AND next_retry_at <= now AND state NOT IN (terminal)`, then a STARTED log row in the same transaction. Exactly one of several concurrent workers matches.
2. **Run** the step with no transaction open, because steps call other services. An exception counts as a retry.
3. **Record.** New state, attempt, `next_retry_at` and merged context, `WHERE version = <claimed version>`, plus the step-log row. On a terminal state the booking is updated too: CONFIRMED, or FAILED with `failure_reason`. All of this is one transaction.

The lease (30 s) makes a crash recoverable. If a worker dies mid-step, the saga simply becomes due again when the lease runs out, and `SagaRunner.runDue` (the recovery loop) picks it up. The step then runs a second time, which is why every step must be idempotent. The remote steps will reuse `SagaContext.idempotencyKey(op)` = `saga-<id>-<op>`, so the participants see a retry, not a new request.

If a worker stalls past its lease while another finishes the step, the stalled worker's record no longer matches `version` and is refused, so the saga is not moved twice or logged twice. The test `aStaleWorkersResultIsRefused` reproduces this.

## What the tests prove (and the break-it checks)

| Test | Claim |
|---|---|
| `SagaTransitionsTest` (29 table rows + 3) | Every legal move goes where ADR-15 says; every other move throws |
| happy path / skips | Six steps in order; STARTED+SUCCEEDED pairs in the log; coins steps SKIPPED when there are no coins |
| failure before pivot | A decline at AUTHORIZE undoes coins then hold, in reverse, and not the authorization itself; the booking is FAILED with the reason |
| retries exhausted | Three timeouts at AUTHORIZE, then void + release + release: the uncertain step is compensated too |
| failed pivot | HOLD_EXPIRED at ISSUE_TICKET compensates payment, coins and hold |
| after the pivot | Six failures at CAPTURE (more than the 3-attempt limit), then success: CONFIRMED, never compensated |
| compensation retries | A release that fails three ways is retried until it works |
| 8 concurrent workers | One ADVANCED, seven NOTHING_TO_DO, the step ran once, version +2 |
| crash with a lease | A leased saga is skipped until the lease ends, then finished by the runner |
| stale worker | The second worker wins; the stale result is refused (LOST); one SUCCEEDED row |
| append-only log | UPDATE and DELETE on `saga_step_log` raise (trigger, V005) |

Break-it checks, each done and then restored:
- **Record without `version = :version`.** The stale worker's result was accepted (ADVANCED instead of LOST), and the step was logged twice.
- **The claim guards.** Removing only `version = :version` was *not* enough to break the concurrency test. `next_retry_at <= now` is a second, independent guard: the winner pushes it out by the lease, and the losers re-check it after waiting on the row lock (READ COMMITTED re-evaluates the WHERE clause on the updated row). With both removed, all 8 workers claimed, the step ran 8 times, and none could record.
- **Dropping the "not after the pivot" guard** on FAILED. Failures after the pivot reached the transition table, which threw, so the saga could not record the attempt.

## Isolation anomalies, and the countermeasures used

Because a saga gives up isolation, other transactions can see and act on its intermediate states. The classic anomalies (Garcia-Molina & Salem 1987; the countermeasures follow Richardson's *Microservices Patterns*) and how this design handles each:

- **Lost update.** One saga overwrites another's change. Seat counts are never read-then-written: a conditional `UPDATE ... WHERE seats_available >= n` decrements them (S16), and the wallet and ledger take row locks inside rewards (S7-S8). The saga row itself is version-guarded.
- **Dirty read.** Someone acts on a change that is later compensated. A held seat reduces `seats_available` and is visible to other buyers, who may see "sold out" for a seat that comes back. That is accepted: the alternative is overselling. The reservation is a **semantic lock**: an ACTIVE hold or reservation marks the resource as pending, not owned.
- **Fuzzy or non-repeatable read.** A saga reads the same thing twice and gets different answers. The booking request's quote is advisory, and the hold is the binding read (S18's notes).
- **Countermeasures used:**
  - *semantic locks* (ACTIVE holds and reservations with TTLs);
  - *commutative updates* (seat counters and coin balances change by deltas, never by assignment);
  - *pessimistic view* (do the risky, reversible things first and the pivot late);
  - *reread value* (the pivot re-checks the hold with `WHERE status='ACTIVE' AND expires_at > now`);
  - *version file* (the saga row's `version`).

## Design choices and trade-offs

- **DB-driven state machine, not a workflow engine** (Temporal, Camunda). The whole flow is visible in two tables, with no extra infrastructure. The cost is that timers, retries and leases are hand-built and must be tested; this note's tests are that work.
- **Claim with a lease, then run outside a transaction.** No database transaction or connection is held across a remote call. The cost is that a stalled worker can cause a duplicate step run. Idempotent steps and the version-guarded record make that harmless.
- **One step per call.** Each step's result is durable before the next step starts. That costs one more round trip per step than chaining steps in memory, and it is what makes "kill any service mid-flow" survivable.
- **Unknown outcome counts as possibly done.** Compensating the uncertain step costs a void or release that may be a no-op. Assuming it did not happen would leak an authorization or reservation, breaking invariant 5.
- **No retry limit after the pivot.** A stuck capture keeps a saga in COINS_COMMITTED indefinitely, with a growing `attempt`. The alternative, giving up, would leave a ticket issued and unpaid. Stuck sagas need an alert. The `attempt` column and the `booking.saga.step{result=retry}` counter feed one; dashboards come in S24.
- **The STARTED log row costs one insert per step.** It shows "began but never finished" after a crash, which the timeline makes visible to the user and to operators.
- **The orchestrator is not wired into the running service yet.** There are no real steps until S21, so the S18 bookings stay STARTED. The runner exists and is tested; S21 schedules it.
