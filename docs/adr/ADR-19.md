# ADR-19 Payment modelling

**Decision:** Payments are authorize-then-capture, through a separate payment simulator service with its own database. The simulator's state machine is `AUTHORIZED -> CAPTURED | VOIDED` and `CAPTURED -> REFUNDED`; a `DECLINED` payment starts and stays declined. Chaos knobs inject latency, 503s, declines, held ("dropped") responses and duplicate webhooks.

**Implementation notes (S14):**
- Compensation before capture is a `void`, which moves no money. Voiding an unknown payment id succeeds with `NOTHING_TO_VOID`, per ADR-16.
- `merchant_ref` (the booking id) is a natural key: one payment per order.
- `POST /payments/void-by-reference` exists for the case where the caller never learned the payment id because its authorize call timed out. If the gateway has no payment for that reference, it leaves a tombstone, so an authorization that lands later is refused (`REFERENCE_VOIDED`).
  - A per-reference advisory lock serializes the two calls.
  - Without the lock, a race test found orphan holds in 3 of 3 runs.
- Declines are stored outcomes (402) and replayed under the same key. A retry never re-rolls the dice.
- Card data is tokens only (`tok_...`). Anything that looks like a card number is refused with 422 `PAN_NOT_ACCEPTED`, and is never logged or stored.

**Chosen over:** an immediate charge with refund as compensation (slower and costlier, and money actually moves), and a mock inside booking-service (no real network boundary, so failure injection would be fake).

**When the alternative wins:** for digital goods delivered instantly, a single charge call is simpler and the auth/capture split adds nothing.
