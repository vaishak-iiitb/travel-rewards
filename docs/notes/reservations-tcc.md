# Reserve / commit / release / clawback (S6)

## Try-Confirm-Cancel, inside an orchestrated saga
ADR-15 chose an orchestrated saga for the booking flow, but uses TCC
semantics for the two resources that need a hold-then-confirm-or-undo
lifecycle: coins here, payment authorization in S14. `reserve` is Try
(hold coins, don't spend them yet), `commit` is Confirm (the booking
succeeded, the coins are permanently spent), `release` is Cancel (an
earlier saga step failed, give the coins back). The saga orchestrator
built in S19-22 will call these three methods directly as one of its step
implementations - this session builds the TCC participant, not the saga
itself.

## FEFO consumption, and why it needs the lot rows locked too
`consumeFromLotsFefo` walks `coin_lots` oldest-expiry-first and decrements
each until the requested amount is satisfied, the same algorithm for both
`reserve` (allocations get recorded, so they can be restored) and
`clawback` (allocations are irrelevant - the coins are gone for good, no
restore is ever coming). `CoinLotRepository.lockUnexpiredFefo` takes
`FOR UPDATE` on every lot it returns, for the same reason the wallet row
needs locking (ADR-08): without it, two concurrent reservations could both
read lot A as having 100 remaining, both decide to take 60 from it, and
both succeed - a lost update that oversells the lot even though the wallet
row lock alone would have caught the *aggregate* overspend. Locking lots
too closes that gap. Lock order is always wallet row, then lot rows - never
the reverse - keeping it the same direction as every other wallet operation
rules out a deadlock between two transactions that both need both locks.

## The headline concurrency test
200 threads each try to reserve 1 coin from a wallet funded with exactly
50. If the locking is correct, exactly 50 succeed and the other 150 fail
cleanly with `InsufficientBalanceException` - never more than 50 succeeding
(oversold reservations), never fewer (lost availability), and the failed
150 must leave the wallet completely unchanged (proven by
`reservingMoreThanAvailableThrowsAndChangesNothing`, the single-threaded
version of the same property). This is the exact test ADR-08 names as the
proof the locking strategy works, scaled from "prove one failure leaves no
trace" to "prove five hundred attempts converge on the right number under
real contention."

One implementation pitfall worth naming for interviews: a `CyclicBarrier`
sized for 200 parties needs 200 threads genuinely in flight to trip at all
- a smaller thread pool recycling threads across 200 submitted tasks will
never reach the barrier and hangs forever, not fails. Thread pool size,
barrier party count, and submitted task count all have to match for a
"everyone starts at once" stress test to actually run.

## Idempotency: three different mechanisms for three different shapes of operation
- **reserve**: `UNIQUE(booking_ref)` on `coin_reservations`, the same
  insert-then-fallback-select shape as everywhere else in this codebase.
- **commit / release**: a conditional status transition
  (`UPDATE ... WHERE status = 'RESERVED'`) - no separate idempotency table
  needed, because the reservation's own status *is* the idempotency marker.
  Calling `commit` twice: the first call transitions RESERVED -> COMMITTED
  and posts the ledger journal; the second call sees status already
  COMMITTED and returns immediately, doing nothing.
- **clawback**: has no natural "does a row already exist for this" marker
  the way `reserve`'s reservation row or `WalletService.credit`'s coin lot
  does, because a clawback doesn't create a new row - it shrinks existing
  ones. This is why `LedgerService.tryPost` was added this session: it
  tells the caller directly whether *this* call was the one that inserted
  the journal, which is the only reliable signal for whether the
  lot/wallet mutation should happen.

## The clawback shortfall policy
A refund can ask to claw back more coins than the user currently has
available, if they already spent some of the original earn on a booking.
Three policies were considered: reject the clawback outright (pushes the
decision to manual ops review, adding workflow machinery this project
doesn't have yet); let the wallet go negative (represents it as a debt the
user must earn back - rejected because `coin_wallets.available` already has
`CHECK (available >= 0)`, and relaxing that constraint for one rare case
would weaken the invariant everywhere); or claw back whatever is available
and treat the rest as an absorbed business loss. The third was chosen:
`ClawbackResult.shortfall` reports exactly how much couldn't be recovered,
logged as a warning today, a natural metric/alert candidate for S24. The
ledger only ever records the coins that *actually* moved (`amountToClaw`,
never the shortfall) - a shortfall is the absence of a movement, not a
movement with a weird sign, so it has no ledger entry of its own.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Clawback shortfall | Partial clawback, report shortfall, absorb as loss | Negative wallet balance / Reject + manual review | Negative balance wins if the business model is "user owes us coins back"; manual review wins once real fraud/ops tooling exists to act on the flag (a stretch goal) |
| Release-after-commit | Rejected with `ConflictException` | Silently succeed as a no-op | A silent no-op would hide a genuine bug in a saga that tries to compensate a step it shouldn't - better to fail loudly here than mask a sequencing error |
| Lot locking in reserve/clawback | `FOR UPDATE` on every candidate lot | Rely on the wallet-level lock alone | Wallet-only locking is *almost* enough (the aggregate can't be overspent) but can still let two operations both decrement the same lot past zero - a real bug the wallet-level check alone wouldn't catch |
| `tryPost` addition to LedgerService | New method, `post()` kept as a compatible wrapper | Change `post()`'s return type directly | Changing `post()`'s signature would have forced touching every S4/S5 caller and test for a capability only one new caller (clawback) actually needs |
