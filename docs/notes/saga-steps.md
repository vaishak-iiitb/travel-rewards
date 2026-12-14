# S21: the real saga steps, from hold to ticket

S19 built the orchestrator with fake steps. S20 built the remote clients. S21 adds the four steps that run up to and including the pivot (`booking/saga/steps/`). It does not yet wire them into the running app; that is S22.

| Step | Forward | Fails with | Compensation |
|---|---|---|---|
| HOLD_INVENTORY | `HoldService.create` (idempotent per booking) | `SOLD_OUT`, `HOLD_CONFLICT` | release the booking's hold, if still ACTIVE |
| RESERVE_COINS (only if coins > 0) | `POST /internal/reservations` with `booking_ref = booking id`, TTL 3600 s | `INSUFFICIENT_COINS`, `COINS_<code>` | `release-by-booking-ref` (tombstones a ref it never saw) |
| AUTHORIZE_PAYMENT (only if cash > 0) | extend the hold, then authorize with `merchant_ref = booking id` | `HOLD_EXPIRED`, `PAYMENT_DECLINED: <code>`, `PAYMENT_<code>` | void by reference (tombstones a reference it never saw) |
| ISSUE_TICKET (the pivot) | one local transaction: confirm hold, PNR, tickets | `HOLD_EXPIRED`, `HOLD_<status>` | none: nothing before the pivot can be undone after it |

Every remote call uses an idempotency key that does not depend on the attempt (`saga-<id>-<op>`), so a retry after a timeout replays the call instead of repeating its effect.

## The pivot

`IssueTicketStep` does all of this in one Postgres transaction:

1. `SELECT pnr FROM bookings WHERE id = ? FOR UPDATE`. If a PNR is already there, the step ran before (perhaps the record was lost after the commit) and it returns the same result. This lock also serialises two orchestrators that both believe they own the saga.
2. `holds.confirm(holdId)`: `ACTIVE AND expires_at > now`, the same atomic decision the sweeper uses (ADR-18). If it returns false, the seats are gone or about to go: Failed `HOLD_EXPIRED`, and the saga compensates (void, release).
3. A PNR: 6 characters of Crockford base32 (no I, L, O or U; 32^6 ≈ 1.07 × 10^9 codes), drawn from SecureRandom. It is written under a **savepoint** (`PROPAGATION_NESTED`). On a unique violation only the savepoint rolls back, and the step draws again, up to 10 times.
4. Tickets, one per passenger in `seq` order: `999` + a 10-digit number from `ticket_no_seq`; the numbers are simulated and issued by no real airline. `ON CONFLICT (booking_id, passenger_id) DO NOTHING`.

Confirming the hold and assigning the PNR commit together or not at all. That gives "ticketed if and only if the seats are confirmed" without a distributed protocol.

## Tests (`SagaStepsTest`, 10, real Postgres)

Rewards and payment are in-memory stand-ins that behave like the real services: idempotent per ref, tombstones, `tok_decline_*` declines. Their HTTP adapters are tested against WireMock in `ResilientClientsTest`.
- Happy path: hold CONFIRMED, seats taken, PNR matches the CHECK, one ticket per passenger, invariant 1 holds.
- All-coins booking: payment is never called.
- Ticketing twice gives the same PNR and the same tickets.
- Declined payment: coins released, hold released, seats back, booking FAILED with `PAYMENT_DECLINED: insufficient_funds`, no void.
- Too few coins: hold released, payment never called.
- Sold out: fails before any remote call.
- Authorize times out three times (`maybeExecuted`): the saga exhausts, voids by reference, and a late authorize is then refused by the tombstone.
- Hold swept before the pivot: void, release, no PNR, no tickets.
- Hold past its TTL but not yet swept: the pivot refuses it, and compensation releases it.
- 20 sagas reach the pivot together (CyclicBarrier, pool 20) and all draw the same first PNR. All 20 get unique PNRs, with exactly 19 redraws.

Break-it checks:
- Writing the PNR without the savepoint made the race test fail: the collision aborts the whole pivot transaction, and the step returns RETRY_SCHEDULED instead of ADVANCED.
- `confirm` ignoring `expires_at` made "past its TTL but not yet swept" reach CONFIRMED instead of COMPENSATED.

## Design choices and trade-offs

- **Random PNRs with a retry, not a sequence.** A sequence would make PNRs guessable, and a PNR plus a surname is the usual lookup key. At 1 × 10^9 codes a collision is rare. The race test forces collisions to prove the retry works. The cost is a nested transaction (savepoint) per attempt.
- **The hold is extended before authorizing.** A payment that is authorized just as the hold expires would be voided at once. Extending first (bounded by the 15-minute hard cap) closes most of that window. The pivot still checks the TTL, so correctness does not depend on the extension.
- **`booking_ref` and `merchant_ref` are the booking id.** Compensation then needs no id from the forward step. That matters when the forward step's response was lost: release and void work by reference and leave a tombstone, so a delayed forward request cannot create a reservation or authorization that nobody will clean up (invariant 5).
- **A declined payment is a business failure, not something to void.** Nothing was authorized, so the compensation runs from the previous step (coins). A timeout is different: the payment may exist, so EXHAUSTED compensates the uncertain step too.
- **The coin reservation TTL (3600 s) is a known risk after the pivot.** If COMMIT_COINS cannot run for an hour (rewards down), the reservation expires while the booking is ticketed. S22 has to decide what happens then (re-reserve, or record a reconciliation item). It must not be silently dropped.
- **The stand-in clients are in-memory, not WireMock.** These tests are about saga behaviour against real inventory, and scripted fakes keep them fast and deterministic. The HTTP edge (timeouts, 5xx, the breaker) is covered once, in `ResilientClientsTest`. S23's e2e tests run the real services together.
