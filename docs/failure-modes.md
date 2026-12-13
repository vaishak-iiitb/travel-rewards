# Failure modes catalog

What can go wrong across the three services, how it is detected, what the system does about it, and which test proves it. Everything is simulated (cards, money, airline). "Test" names a test class. `E0x...` classes are in the end-to-end suite (`make e2e`, which runs the real jars as processes; see [e2e-report.md](e2e-report.md)).

Invariant numbers refer to HANDOFF 3.2:
1. inventory
2. ledger
3. wallet
4. idempotency
5. saga ends clean
6. integer money

## Requests and retries

| Failure | Detection | Mitigation | Test |
|---|---|---|---|
| Client retries `POST /api/bookings` (double click, timeout) | `Idempotent-Replayed: true` on the replay | `IdempotentExecutor`: the key row, the booking and the stored 202 commit in one transaction. A concurrent duplicate gets 409 `IDEMPOTENCY_KEY_IN_PROGRESS`. The same key with a different body gets 422. | BookingApiIntegrationTest, E01 (replay) |
| Booking's call to rewards or payment times out after the effect committed (ambiguous) | `RemoteResult.Unavailable(maybeExecuted=true)`; `booking.client.call{result}` | Idempotency keys do not depend on the attempt (`saga-<id>-<op>`), so the retry replays the stored outcome. If retries run out before the pivot, compensation works **by reference** (release by `booking_ref`, void by `merchant_ref`) and leaves a tombstone that refuses the late original. | ResilientClientsTest, SagaStepsTest, E02 (dropped response) |
| Payment gateway returns 503s | `payment.chaos.injected`, `booking.client.call{result=unavailable}` | Retry(CircuitBreaker(Bulkhead)): 3 HTTP attempts with jittered backoff, then saga-level retries with backoff. 4xx is never retried at the HTTP level. | ResilientClientsTest, E02 (flaky gateway) |
| Card declined | `payment.operations{type="payment.declined"}`; booking `FAILED`, `failure_reason = PAYMENT_DECLINED: <code>` | A decline is a business answer. The saga compensates from the previous step (coins, then seats); there is nothing to void. | SagaStepsTest, E01, E02 |
| Rewards or payment slow or overloaded | breaker transitions `booking.client.breaker.transition` | A bulkhead (10 concurrent, 50 ms wait) stops one slow dependency from tying up every thread. An open breaker fails fast, and the saga retries later. | ResilientClientsTest |

## Concurrency

| Failure | Detection | Mitigation | Test |
|---|---|---|---|
| Two bookings race for the last seat | 409 `SOLD_OUT` / `FAILED SOLD_OUT` | A conditional decrement, `UPDATE ... WHERE seats_available >= n`; a CHECK keeps `seats_available >= 0` | HoldServiceTest, E05 |
| Two bookings spend the same coins | `FAILED INSUFFICIENT_COINS` | The rewards wallet row is locked; lots are consumed FEFO; the reservation is idempotent per `booking_ref` | ReservationServiceTest, E05 |
| A hold expires while the saga confirms it | none needed | Confirm and expiry are one conditional update each (`ACTIVE AND expires_at > now`), so exactly one wins. The pivot refuses a hold past its TTL even if the sweeper has not run yet. | HoldExpiryTest (race x1000), SagaStepsTest |
| Two workers drive the same saga | `Outcome.LOST`, log warning | The claim bumps the version and leases `next_retry_at`; the record is version-guarded. A step that runs twice is harmless because every step is idempotent. | SagaOrchestratorTest, SagaRecoveryTest (20 runners) |
| PNR collision | none needed | A random Crockford PNR, a UNIQUE index, and a retry under a savepoint | SagaStepsTest (20-way forced collision) |
| A release races a late reserve for the same booking | `409 BOOKING_REF_RELEASED` | A per-ref advisory lock plus a tombstone in rewards | ReservationServiceTest (race x200) |

## Crashes

| Failure | Detection | Mitigation | Test |
|---|---|---|---|
| A cancellation step is refused (payment not refundable, reservation not committed) | the saga stays CANCELLING; `booking.saga.stuck` | CANCEL steps (S27) are retried until they succeed and never walked back; a refusal cannot fix itself, so an operator looks (runbook: stuck saga). | SagaRecoveryTest (crash around each cancel step), E06 |
| booking-service dies mid-step (before or after the effect) | the saga stays non-terminal; `booking.saga.stuck` if it lasts | State lives in `saga_instances`. When the lease runs out, the recovery runner (every 1 s) claims the saga again and re-runs the step with the same key. The pivot is replay-safe (an existing PNR means done). | SagaRecoveryTest (every step, before and after its effect), E04 (kill -9 during reserve, authorize, commit, capture) |
| rewards or payment dies mid-request | `booking.client.call{result=unavailable}` | The request either committed (replayed later) or did not (redone). If the service stays down past the saga's retry budget, compensation runs by reference. | E04 (kill -9 rewards and payment) |
| booking-service dies between the 202 and the saga start | none needed | The saga row is written in the same transaction as the booking. The kick-off is only a shortcut; the runner picks the saga up. | SagaRecoveryTest, E04 |
| A process dies holding a seat hold | `booking.holds.active`; the sweeper | Holds expire after 10 min (15 min hard cap). The SKIP LOCKED sweeper gives the seats back. | HoldExpiryTest |
| A reservation is never committed or released | `rewards.reservations.swept` | The reservation TTL (≤ 1 h) and the rewards sweeper release it | ReservationServiceTest, RewardsJobsTest |

## Dependencies down

| Failure | Detection | Mitigation | Test |
|---|---|---|---|
| Rewards down | `booking.rewards.wallet.unavailable`, client metrics | The coin pre-check fails open. Cash-only bookings are unaffected. A coin booking retries, gives up, and waits in compensation (PENDING) until rewards returns, then ends `FAILED` with nothing held. | E03 |
| Payment down | client metrics, breaker | Before the pivot: retry, then compensate. After the pivot: retry forever with backoff (capped at 5 min); `CONFIRMED` waits for the capture. | SagaRecoveryTest, E04 |
| Kafka down | `rewards.outbox.unpublished`, `rewards.outbox.lag.seconds`, `booking.outbox.unpublished`, `booking.outbox.lag.seconds` | Kafka is not on any request path. Events wait in each service's outbox table and are published when Kafka returns, in order (advisory-lock leader). | OutboxPublisherTest, E03 (docker pause) |
| Redis down | `booking.search.cache{result=error}` | The search cache fails open to Postgres. Redis health is not part of readiness. | SearchCacheFailOpenTest |
| Redis down (rate limiter) | `ratelimit.decisions{result=error}`, a WARN per decision | Each rule follows its policy. Login and register fail closed (503 `RATE_LIMITER_UNAVAILABLE`); every other rule fails open, so bookings and search keep working without limits. The rewards access-token denylist also fails open (S12). | RateLimiterTest, booking RateLimitIntegrationTest, LoginRateLimitIntegrationTest |
| Redis down (velocity rules, S27) | `velocity.decisions{result=error}`, a WARN per decision | Both booking velocity rules fail open: bookings are accepted unchecked. The gateway authorization and the database invariants are unaffected. | SlidingWindowLimiterTest, VelocityIntegrationTest |
| Postgres down | readiness probe fails | Nothing to fall back to: requests fail with 5xx and are retried by clients with the same idempotency key. No partial effects, because each change is one local transaction. | (not tested) |

## Things retrying cannot fix

| Failure | Detection | Mitigation | Test |
|---|---|---|---|
| A coin reservation expires (1 h) before COMMIT_COINS (rewards down that long after ticketing) | `booking.saga.stuck > 0` (unfinished sagas older than 15 min), step log `COINS_NOT_COMMITTED: RESERVATION_EXPIRED` | Deliberately not automated: an operator re-creates the reservation or writes the coins off, and the next retry passes. See [notes/saga-recovery.md](notes/saga-recovery.md). | SagaRecoveryTest |
| An authorization expires (7 d) before capture | the same | the same | (by analogy) |
| Ledger, wallet and lots drift (a bug) | `rewards.reconciliation.mismatches` (nightly reconciliation, logs `RECONCILIATION MISMATCH`) | Investigate; never auto-correct. The ledger is append-only, so drift can be traced. | RewardsJobsTest, E99 (checker self-test) |
| Poison card-transaction message | `rewards.consumer.messages{result}`, DLQ depth | Retry topics 5 s / 1 m, then the DLQ; `make replay-dlq` after a fix | CardTransactionConsumerIntegrationTest |

## Known gaps

- No load shedding at booking's edge yet (S25). A burst queues on Tomcat threads.
- Booking's outbox has no lag or unpublished metric (rewards has both). Planned for S24.
- Breaker and bulkhead settings are defaults, not tuned against measured load (S26).
- A user token revoked in rewards is refused by booking too: both read the same Redis denylist. While Redis is down, both fail open, and the token stays valid until it expires (≤ 15 min).
