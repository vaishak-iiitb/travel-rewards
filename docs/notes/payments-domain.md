# S14: Payments domain and the payment simulator

API: `docs/api/payments.md`. Decision: ADR-19. Everything here is simulated: no card network, no acquirer, no real money, and no PCI-DSS scope.

## The real-world lifecycle (what the simulator imitates)
- **Authorization.** The merchant asks the issuer, through the acquirer and the card network, to approve an amount. If approved, the issuer places a **hold** on the cardholder's available credit. No money moves yet. A hold lapses after some days if it is never captured; this simulator uses 7.
- **Capture.** The merchant asks to actually take the authorized amount, usually when the goods ship or the ticket is issued.
- **Clearing and settlement.** Captured transactions are batched to the network (clearing). Funds then move from issuer to acquirer to merchant, minus interchange and fees (settlement), typically T+1 to T+2.
  - The simulator stops at "captured" and does not model settlement.
  - The spend simulator's AUTHORIZED, then CLEARED, events on the rewards side are this same lifecycle, seen from the issuer.
- **Void vs refund.**
  - A *void* cancels an uncaptured authorization: the hold disappears, no money ever moved, and it costs (almost) nothing.
  - A *refund* returns captured money: a new money movement, it can take days, and it may cost fees.
  - This is why ADR-19 puts capture last in the saga: before capture, compensation is just a void.
- **Reversal vs refund on the issuer side.** On the issuer side, a reversal (the spend simulator's REVERSED) undoes an authorization; a refund (REFUNDED) is a later credit after clearing. Rewards treats them differently: a REVERSED transaction never earned coins, while a REFUNDED one claws them back.
- **Chargebacks.** The cardholder disputes a cleared charge through their issuer. The network takes the money back from the merchant pending evidence, and the merchant can re-present it.
  - This is not simulated. In a real system it would arrive as an asynchronous event (a webhook) long after the booking.
  - It would need its own flow: freeze the coins earned or redeemed, then reverse or restore them depending on the outcome.
- **Card network basics.** The parties are the cardholder, the issuer (the card's bank), the network (Visa, Mastercard, RuPay), the acquirer (the merchant's bank) and the gateway or processor (what this simulator pretends to be). The MCC (merchant category code) identifies the merchant's business; rewards rules key off it.

## What is real vs simulated here
| Real in this repo | Simulated or absent |
|---|---|
| An HTTP boundary with timeouts, retries and idempotency keys | Any card network, issuer or acquirer |
| The state machine and its concurrency control | Settlement, interchange, fees, FX |
| Ambiguous outcomes (held responses) and duplicate webhooks | Chargebacks, 3-D Secure, fraud scoring |
| Token-only card data (a PAN is refused with 422) | Tokenization itself (`tok_...` strings are just names), PCI-DSS |

**PCI-DSS is out of scope.** The simulator never accepts, stores or logs a card number. A request with a PAN-shaped `card_token` is refused before any processing. Claiming compliance would need audited controls this project does not have.

## Ambiguous timeouts and how the design survives them
A timeout tells the caller nothing about whether the gateway acted. The `drop_response_pct` knob makes exactly that happen: the authorization commits, then the response is held past the caller's read timeout.

The caller's correct move is to **retry with the same Idempotency-Key**. The retry replays the stored outcome, either 201 AUTHORIZED or 402 DECLINED, and never authorizes twice. This is shown by `aDroppedResponseCommitsTheEffectAndTheRetryReplaysIt`.

If retries are exhausted (the gateway is down), the saga compensates **without knowing the payment id**, using `POST /payments/void-by-reference`:
- If the authorization exists, it is voided.
- If it doesn't exist yet, a tombstone refuses it when it lands.
- A per-reference advisory lock (`pg_advisory_xact_lock(hashtextextended(merchant_ref))`) serializes the two calls. Without it, the void can miss an uncommitted authorization, and the authorization can miss the tombstone.
- `aLateAuthorizationRacingTheVoidNeverLeavesALiveHold` races them 40 times. With the lock removed, the test found an orphan AUTHORIZED in 3 of 3 runs.

## Idempotent retries, three layers (same pattern as rewards S13)
1. The `Idempotency-Key` replays the exact response, including a 402 decline. Declines are stored outcomes, so a retry can't re-roll the chaos RNG into an approval.
2. `merchant_ref UNIQUE` gives one payment per order, whatever key is sent. A repeat with the same details returns the existing payment. Different details get 409 `MERCHANT_REF_CONFLICT`.
3. The operations are idempotent by state: capture-after-capture, void-after-void and refund-after-refund are no-ops that return 200. Voiding a declined or unknown payment is success with `NOTHING_TO_VOID`, because compensation must be able to finish.

## Webhook duplication
- Gateways deliver webhooks at least once, and in practice they do redeliver: after timeouts, after a non-2xx from the receiver, and sometimes for no visible reason.
- Here each state change goes into the outbox in the same transaction as the change (the S11 `OutboxPublisher`, reused with an HTTP sender). Delivery is ordered, and it stops at the first failure.
- `duplicate_webhook_pct` sends a delivery twice with the same `Webhook-Id`. A receiver must dedupe on that id, exactly like `processed_messages` on the Kafka side.
- Booking does not consume these webhooks yet. The saga learns outcomes from synchronous responses and retries (ADR-16). Webhooks are where a real merchant would learn about chargebacks and late settlements.

## Chaos determinism
- Each POST draws exactly three numbers from a seeded `java.util.Random`, in a fixed order (error, decline, drop), even when a knob is 0. So request N's outcome depends only on the seed and N.
- `chaosOutcomesAreDeterministicForASeed` runs 20 authorizations twice with seed 42, expects identical sequences, and expects a different sequence for seed 7.
- Webhook duplication draws from a second RNG, so background deliveries can't shift request outcomes.
- Determinism holds for sequential requests. Concurrent requests draw in arrival order.

## Tests
- `PaymentTransitionsTest` (17): every (status, operation) pair, a check that the table is complete, and the decline-code rules.
- `PaymentApiIntegrationTest` (15, HTTP + Postgres):
  - the lifecycle, illegal moves (409), auth expiry, and declines replayed;
  - one payment per merchant_ref;
  - void of an unknown id, void-by-reference before and after the authorization;
  - the late-authorization race (40 iterations), and capture racing void (20 iterations, exactly one wins);
  - seed determinism, a 503 before the effect, a dropped response then replay, chaos validation;
  - PAN refusal and the API key.
- `PaymentWebhookIntegrationTest` (3, with a JDK `HttpServer` as the receiver): event order and ids, duplicates sharing an id, and redelivery after receiver failures.

## Design choices and trade-offs
- **402 for a decline, stored like a success.** A decline is a business outcome, not an error: storing it means a retry under the same key can't turn into an approval. The cost: a caller must treat 402 as a final answer, not as a failure to retry.
- **Full capture and full refund only.** Partial capture (airline ancillaries) and partial refunds are common in real gateways. They would need amount columns and a running balance per payment. The saga needs neither yet.
- **Auth expiry is lazy.** There is no sweeper: a lapsed authorization simply refuses capture (`AUTHORIZATION_EXPIRED`), and a void still works. A lapsed hold harms no one, and real holds also just lapse on the issuer side.
- **Void-by-reference tombstones are permanent.** A merchant_ref, once voided without a payment, can never be authorized. That is the right call for a booking id, which is never reused. A gateway serving many merchants would scope the tombstones per merchant and expire them.
- **The API key is a single shared secret, and is off when unset.** This simulates the shape of gateway auth (a secret key in a header) without pretending to be secure key management. In production it would be per-merchant keys, rotation, and restricted keys per operation.
- **Webhooks are signed (added after S35)** with HMAC-SHA256 over `<timestamp>.<raw body>`, when a secret is configured. A receiver verifies before parsing and rejects old timestamps to stop replays. The timestamp is inside the MAC, so moving it forward breaks the signature. There is still no receiver in this repo, because the saga learns outcomes from the synchronous responses. Secret rotation, which needs several `v1=` values during the overlap, is not built; the verifier already ignores unknown fields.
- **Chaos lives in the controller, not a servlet filter.** The decline roll has to reach the domain operation, and the dropped response has to happen *after* the idempotent transaction commits. A filter could do the latency and the 503, but not those two.
