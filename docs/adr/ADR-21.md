# ADR-21 Authentication

**Decision:** RS256 JWTs. rewards-service issues them: 15-minute access tokens plus opaque refresh tokens that rotate on every use. Other services validate locally with the public key. Service-to-service calls (booking to rewards) use a separately signed service JWT with `scope=rewards:reserve`. Passwords are hashed with BCrypt, cost 12.

**Implementation notes (S12):**
- Refresh tokens are stored hashed (SHA-256) in Postgres (`refresh_tokens`). Reusing a rotated token revokes its whole family.
- Logout denylists the access token's `jti` in Redis until it expires. If Redis is unreachable, the check fails open; the exposure is bounded by the 15-minute TTL.

**Chosen over:** session cookies + Redis, Keycloak, HS256 shared secret, API keys.

**When the alternative wins:** sessions win for browser-only apps that need instant revocation. Keycloak or another real identity provider wins as soon as you need SSO, MFA or federation. Production service-to-service auth should use mTLS or workload identity, not a hand-rolled service JWT.

**Addendum (after S35): booking reads the denylist too.** Before this change, a logged-out token stayed valid at booking for up to 15 minutes, and a cash-only booking was never re-checked by rewards. Now booking's user decoder carries the same `AccessTokenDenylist` validator. It reads the `auth:denylist:<jti>` keys that rewards writes to the shared Redis. The setting is `booking.auth.denylist-enabled`, on by default. The check fails open, the same as at rewards.
- **Coupling.** Booking now depends on a Redis key format that rewards owns. That format is defined in one class in `platform-commons`, which both services compile against. In a deployment where each service has its own Redis, this needs either a shared auth Redis or an introspection call. Introspection would add a network hop to every request, which is why it was not chosen.
- **Test.** `BookingApiIntegrationTest.aTokenRevokedByLogoutAtRewardsIsRefusedHereToo`. Break-it: with the setting off, the revoked token got 200 instead of 401.

