# Cancellation and refund saga (S27 stretch)

Everything here is simulated: there is no real airline, card network or money.

## What it does
A user cancels a CONFIRMED booking with `POST /api/bookings/{id}/cancel` and gets 202. The booking is then CANCELLING. The saga does three things, in order:
1. Refunds the captured payment in full, at the payment simulator.
2. Gives the coins back. Rewards reverses the redemption into the exact lots the coins came from.
3. Puts the seats back on sale.

After that the booking is CANCELLED, and `booking.cancelled` goes out through the outbox.

**Policy, kept deliberately simple:** a CONFIRMED booking can be cancelled at any time before departure, for a full refund. There are no fees, no partial cancellations and no per-passenger cancellation. The tickets stay in the table as history. A CANCELLED booking's PNR is no longer valid.

## How it fits the existing saga
- **Same saga, reopened.** Cancellation does not get a second saga table or engine. The booking's own `saga_instances` row is reopened:
  - `CONFIRMED` moves to `CANCELLING_PAYMENT`, then `CANCELLING_COINS`, then `CANCELLING_INVENTORY`, and ends `CANCELLED`.
  - The reopen happens in the same local transaction that moves the booking to CANCELLING, under a `FOR UPDATE` lock on the booking row.
  - The version bump, the lease claims, the recovery runner, the stable idempotency keys (`saga-<id>-refund-payment`, `saga-<id>-refund-coins`) and the append-only step log (direction `CANCEL`) all work unchanged.
  - The booking's timeline shows the whole history: booked, confirmed, cancelled.
- **A new step kind, CANCEL.** CANCEL steps run only after the user cancels, and they are retried until they succeed. Once accepted, a cancellation is never walked back, the same way post-pivot steps are never undone. A refusal (`PAYMENT_NOT_REFUNDABLE`, `RESERVATION_NOT_REFUNDABLE`) cannot fix itself. The saga keeps retrying with capped backoff and shows up in `booking.saga.stuck`, which is the runbook's existing path.
- **The transitions stay a pure table.** `SagaTransitions.cancel(CONFIRMED)` is the only way in. In a cancelling state, only DONE moves the saga on. `SagaTransitionsTest` covers every (state, event) pair, including the new states.

## Rewards: refund by booking_ref
`POST /internal/reservations/refund-by-booking-ref` (`ReservationService.refundByBookingRef`) runs in one transaction, taking the booking_ref advisory lock, then the wallet lock:
- the reservation moves COMMITTED to REFUNDED;
- a `REDEEM_REFUND` journal is posted (debit `SYS:REDEEMED`, credit the user), keyed by booking_ref, so the ledger's `UNIQUE (source_type, source_id)` refuses a second one;
- each lot allocation is restored;
- `available` goes up.

A refund of an already refunded reservation answers ALREADY_REFUNDED.

Invariants 2 and 3 hold: the journal balances, and lots, wallet and ledger move together. A lot that expired between the booking and the cancellation gets its coins back, and the next expiry run takes them. Refunded coins keep their original expiry, the same rule as a reservation released after its lot expired.

## Design choices and trade-offs
| Choice | Alternative | Why this one |
|---|---|---|
| Reopen the booking's saga | A separate cancellation saga row | One row per booking keeps `UNIQUE (booking_id)`, one timeline and one place to look when something is stuck. The cost is that a CONFIRMED saga is no longer strictly final; `cancel()` is the single, tested way out of it. |
| Money back first, seats last | Seats first | Each step is retried until it succeeds, so the order changes nothing about correctness. Seats last means a seat is never resold while the refund for it is still unsettled. |
| Full refund until departure | Fare rules, fees, partial refunds | Fare rules are product policy, not what this project demonstrates. The hook for them would be a quote step before the refund. |
| Idempotent by state, no Idempotency-Key | Require Idempotency-Key | A repeated cancel finds CANCELLING or CANCELLED and returns 202 with the current state. No response needs storing, because nothing new is created. |
| Coins back into their original lots | A fresh lot with a new expiry | This reverses exactly what the redemption took, and refunds cannot be used to extend coin life. |
| Payment reconciliation checks CANCELLED against REFUNDED | Not checking cancellations | A cancelled booking whose money is still captured is exactly the kind of drift reconciliation exists to catch. CANCELLING bookings are skipped, because they are still refunding. |

## Tests and break-it checks
- `SagaRecoveryTest`:
  - kills the worker before and after each cancellation step, then checks that each saga ends CANCELLED with exactly one refund effect per service, seats back, the hold CANCELLED, and one `booking.confirmed` plus one `booking.cancelled` event;
  - checks the policy (PENDING, FAILED, another user's booking, departed);
  - checks that two cancels at once start one cancellation.
- `ReservationServiceTest`: refund to the exact lots, refusals, and racing refunds.
- `RewardsApiIntegrationTest` and `BookingApiIntegrationTest`: the endpoints over HTTP.
- e2e `E06CancellationTest`, against the three real services:
  - cancel and check that the wallet, seats and payment are all back;
  - kill booking while the payment refund is in flight, then check it resumes and refunds once.

  The e2e invariant checker now requires a CANCELLED booking to have a CANCELLED hold, a REFUNDED reservation and payment, and exactly two events.
- Break-it checks:
  - Without `FOR UPDATE` on the booking row, two concurrent cancels both read CONFIRMED, and the loser failed with "is CONFIRMED but its saga is not".
  - With the hold's CONFIRMED guard widened to also match CANCELLED, a re-run after a crash restored the seats twice. The seats CHECK refused it, and the saga never reached CANCELLED.
  - Without the refund's locks, the losing side of two racing refunds failed on a stale read. The status guard still stopped a double credit.
