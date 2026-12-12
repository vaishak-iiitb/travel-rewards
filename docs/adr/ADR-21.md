# ADR-21 Authentication

**Decision:** RS256 JWTs. rewards-service issues them: 15-minute access tokens plus opaque refresh tokens that rotate on every use. Other services validate locally with the public key. Service-to-service calls (booking to rewards) use a separately signed service JWT with `scope=rewards:reserve`. Passwords are hashed with BCrypt, cost 12.

**Implementation notes (S12):**
- Refresh tokens are stored hashed (SHA-256) in Postgres (`refresh_tokens`). Reusing a rotated token revokes its whole family.
- Logout denylists the access token's `jti` in Redis until it expires. If Redis is unreachable, the check fails open; the exposure is bounded by the 15-minute TTL.

**Chosen over:** session cookies + Redis, Keycloak, HS256 shared secret, API keys.

**When the alternative wins:** sessions win for browser-only apps that need instant revocation. Keycloak or another real identity provider wins as soon as you need SSO, MFA or federation. Production service-to-service auth should use mTLS or workload identity, not a hand-rolled service JWT.
