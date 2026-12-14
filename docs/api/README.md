# API index

All APIs are JSON over HTTP with snake_case fields. Money is integer paise; 1 coin = Rs 1. Errors are `application/problem+json` with an `error_code`. Each running service serves its OpenAPI document at `/v3/api-docs` and Swagger UI at `/swagger-ui.html`. Everything is simulated.

| Service | Reference | Public (user JWT or none) | Internal |
|---|---|---|---|
| rewards-service :8081 | [rewards.md](rewards.md) | `POST /api/auth/register`, `/login`, `/refresh`, `/logout`; `GET /api/me`, `/api/users/{id}`, `/api/wallet`, `/api/wallet/lots`, `/api/ledger/statement`, `/api/transactions` | `POST /internal/reservations`, `/{id}/commit`, `/{id}/release`, `/release-by-booking-ref`, `/refund-by-booking-ref`; `GET /internal/reservations/{id}` (service JWT, scope `rewards:reserve`, Idempotency-Key) |
| booking-service :8082 | [booking-search.md](booking-search.md), [booking.md](booking.md) | `GET /api/flights/search` (no auth); `POST /api/bookings` (Idempotency-Key, 202); `POST /api/bookings/{id}/cancel` (202, S27); `GET /api/bookings/{id}`, `GET /api/bookings` | (none) |
| payment-simulator :8083 | [payments.md](payments.md) | (none; called by booking-service with an API key) | `POST /payments/authorizations`, `/payments/{id}/capture`, `/{id}/void`, `/void-by-reference`, `/{id}/refund`; `GET /payments/{id}`; `/admin/chaos` |

Cross-cutting:
- **Auth:** RS256 user tokens are issued by rewards and validated locally by booking. Service tokens are for `/internal/**` (docs/notes/auth-jwt.md, ADR-21).
- **Idempotency:** `Idempotency-Key` (1-255 printable ASCII). The same key with the same body replays the stored response with `Idempotent-Replayed: true`; the same key with a different body gives 422 (ADR-20, docs/notes/api-idempotency.md).
- **Rate limits:** 429 `RATE_LIMITED` with `Retry-After`. Login and register return 503 when the limiter is down (ADR-22).
- **Correlation:** send `X-Correlation-Id` (it is echoed and logged); otherwise one is generated.
- **Pagination:** keyset cursors (`next_cursor`, `?cursor=`).
- **Events:** [docs/event-contracts.md](../event-contracts.md).
- **Bruno collection:** `docs/api/bruno/rewards/`.
