# Payment simulator API

Base URL (local): `http://localhost:8083`. This is a **simulated** card gateway: there is no card network, no real money, and no PCI-DSS scope. It exists to give the booking saga a real remote boundary that can be made to fail.

Auth is `Authorization: Bearer <PAYMENT_API_KEY>` on `/payments/**` and `/admin/**`. When `PAYMENT_API_KEY` is unset, the check is off and a warning is logged; that mode is for local dev only. JSON is snake_case, amounts are integer paise, and errors are problem+json with an `error_code`. Every POST needs an `Idempotency-Key`, with the same rules as rewards (`docs/api/rewards.md`): a replay carries `Idempotent-Replayed: true`.

| Method and path | Body | Success | Errors |
|---|---|---|---|
| `POST /payments/authorizations` | `{merchant_ref, amount_paise, currency, card_token}` | 201 `status: AUTHORIZED`, or **402** `status: DECLINED` with `decline_code` (stored and replayed) | 409 `MERCHANT_REF_CONFLICT`; 409 `REFERENCE_VOIDED`; 422 `PAN_NOT_ACCEPTED`, `INVALID_CARD_TOKEN`, `VALIDATION_FAILED` |
| `POST /payments/{id}/capture` | none | 200 `CAPTURED`. Capturing an already-captured payment returns it unchanged. | 404; 409 `PAYMENT_NOT_CAPTURABLE`; 409 `AUTHORIZATION_EXPIRED` (the 7-day hold has lapsed) |
| `POST /payments/{id}/void` | none | 200 `{outcome: VOIDED, ALREADY_VOIDED or NOTHING_TO_VOID, payment?}`. An unknown id is a success. | 409 `PAYMENT_NOT_VOIDABLE` (captured: refund it instead) |
| `POST /payments/void-by-reference` | `{merchant_ref}` | 200, same shape as void. An unknown reference is tombstoned. | 409 `PAYMENT_NOT_VOIDABLE` |
| `POST /payments/{id}/refund` | none | 200 `REFUNDED` (full refund only). Refunding an already-refunded payment returns it unchanged. | 404; 409 `PAYMENT_NOT_REFUNDABLE` |
| `GET /payments/{id}` | | 200 | 404 |

A payment has these fields: `payment_id`, `merchant_ref`, `status`, `amount_paise`, `currency`, `decline_code`, `authorized_at`, `auth_expires_at`, `captured_at`, `voided_at`, `refunded_at`.

**Test card tokens.**
- `tok_decline_<code>` always declines with `decline_code = <code>`, for example `tok_decline_insufficient_funds`.
- Any other `tok_...` token is approved, unless the chaos engine rolls a `generic_decline`.

## Chaos (`/admin/chaos`)

- `GET` reads the knobs.
- `PUT` replaces all of them and restarts the RNG from `seed`.
- `POST /admin/chaos/reset` turns everything off.

```json
{"latency_ms":0,"error_pct":0.0,"decline_pct":0.0,"drop_response_pct":0.0,
 "drop_response_hold_ms":5000,"duplicate_webhook_pct":0.0,"seed":0}
```

| Knob | Effect | Safe to retry? |
|---|---|---|
| `latency_ms` | Added before handling every POST. | n/a |
| `error_pct` | 503 `GATEWAY_UNAVAILABLE` **before** any effect. | Yes, with the same key. |
| `decline_pct` | An authorization declines with `generic_decline`. | The decline is stored; the same key replays it. |
| `drop_response_pct` | The effect **commits**, then the response is held for `drop_response_hold_ms`. A caller with a shorter read timeout cannot tell whether it happened. | Yes: the same key replays the real outcome. |
| `duplicate_webhook_pct` | A webhook is delivered twice with the same `Webhook-Id`. | Receivers dedupe on that id. |

Each POST draws exactly three numbers in a fixed order, so a seed gives the same outcomes for the same request sequence. Webhooks use a second RNG.

## Webhooks

Set `PAYMENT_WEBHOOK_URL` to enable them. Every state change (`payment.authorized`, `payment.declined`, `payment.captured`, `payment.voided`, `payment.refunded`) is written to the outbox in the same transaction as the change. It is then POSTed at least once, in order, with the header `Webhook-Id: <event_id>`:

```json
{"event_id":"…","type":"payment.captured","occurred_at":"…",
 "payment":{"payment_id":"…","merchant_ref":"…","status":"CAPTURED","amount_paise":50000,"currency":"INR"}}
```

A non-2xx response or a timeout is retried on the next poll (default every 500 ms). **Signature.** When `PAYMENT_WEBHOOK_SECRET` is set, every delivery carries `Webhook-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`, and is re-signed on each attempt. A receiver should:
1. Verify against the **raw** bytes, before parsing.
2. Reject a timestamp more than about 5 minutes away from its own clock.
3. Then dedupe on `Webhook-Id`.

`WebhookSignature.verify` in `platform-commons` does steps 1 and 2. Without a secret, webhooks are sent unsigned and the simulator logs a warning at startup (local dev only). The scheme follows the common gateway pattern; it is simulated and is not any real gateway's format.

## Lookup by merchant reference
`GET /payments/by-reference/{merchant_ref}` (same API key) returns the payment for that order as `PaymentView`, or 404 if none was ever created. `merchant_ref` is unique, so there is at most one. Booking's nightly payment reconciliation uses it.

