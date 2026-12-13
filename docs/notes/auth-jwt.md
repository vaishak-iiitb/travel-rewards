# Authentication: JWT, refresh rotation, service tokens (S12)

Code:
- `rewards-service` `auth/` (AuthService, SecurityConfig, AccessTokenIssuer, RefreshTokenRepository); `platform-commons` `security/AccessTokenDenylist` (moved after S35 so booking reads it too).
- `platform-commons` `security/` (PemKeys, JwtSupport, ServiceTokenIssuer, CurrentUser).

Migration: V004 `refresh_tokens`. Decision: ADR-21.

## Tokens
| Token | Format | Lifetime | Stored server-side? | Revocation |
|---|---|---|---|---|
| Access | RS256 JWT: `iss=travel-rewards`, `aud=travel-rewards-api`, `sub=<user id>`, `scope=user`, `jti` | 15 min | No | `jti` denylisted in Redis on logout, until `exp` |
| Refresh | 32 random bytes, base64url, opaque | 30 days | SHA-256 hash only | Its family is revoked on logout or on reuse |
| Service | RS256 JWT signed with the **service** key: `iss=sub=booking-service`, `aud=rewards-service`, `scope=rewards:reserve` | 5 min, cached | No | Only by expiry |

**JWT anatomy.** A JWT is `base64url(header).base64url(claims).signature`. It is signed, **not encrypted**: anyone can read the claims. So the access token holds only a user id, and no email or other PII.

**RS256 vs HS256.** With HS256, every service that verifies tokens holds the same secret, and so can also *mint* them. With RS256, only rewards holds the private key, while booking and any other service get the public key.

The decoder:
- pins the algorithm to RS256. `alg=none` and HS256-with-the-public-key confusion are rejected; see the tests.
- checks `exp` and `nbf` with zero clock skew, using the injected `Clock`.
- checks `iss` and `aud`.

## Refresh rotation and reuse detection
```
refresh(R):  BEGIN; SELECT ... WHERE token_hash = sha256(R) FOR UPDATE
   not found                  -> 401
   status ROTATED or REVOKED  -> revoke the whole family; COMMIT; 401   (reuse means theft, or a client racing itself)
   expired                    -> 401
   ACTIVE                     -> mark ROTATED; insert R' (same family) ACTIVE; issue a new access token; COMMIT
```
- A stolen refresh token gets one use at most before the legitimate client's next refresh trips reuse detection, which logs both parties out.
- **Strictness has a cost.** Two concurrent refreshes with the same token (a buggy client, or two tabs) are treated as reuse. Test `concurrentRefreshesOfOneTokenNeverYieldTwoLiveSessions`: at most one succeeds, and even that one's family is then revoked. Some systems allow a short grace window. We chose to be strict.
- Tokens are stored only as SHA-256 hashes. A database dump does not yield usable tokens. A slow hash is unnecessary: the tokens are 256-bit random values, not guessable passwords.

## Logout and the Redis denylist (fail-open)
Logout revokes the refresh family in Postgres, which is durable, and writes `auth:denylist:<jti>` to Redis with TTL = time until `exp`. The user decoder carries a validator that rejects listed `jti`s.

If Redis is down, the denylist **fails open**: the check is skipped with a warning. The worst case is that a logged-out access token works until it expires, at most 15 minutes. Failing closed would log out every user whenever Redis blips. That's why Redis health does not affect readiness (`management.health.redis.enabled=false`).

## Passwords and login
- BCrypt, cost 12 in production. Tests use cost 4 for speed.
- An email is normalized (trimmed, lower-cased) before uniqueness checks.
- A password must be 10-128 characters (NIST 800-63B favours length over composition rules).
- **No user enumeration on login.** An unknown email still runs BCrypt against a dummy hash. Timing and the error (`401 INVALID_CREDENTIALS`) match a wrong password.
  - Registration does say `409 EMAIL_TAKEN`. Hiding that requires an email-verification flow, which is out of scope and listed as a limitation.
- Simulator-provisioned users have the hash `!PROVISIONED-NO-LOGIN`, which BCrypt can never match.
- Rate limiting and lockout come in S25.

## Authorization: owner-only by construction
Controllers take the user id from `CurrentUser.id()`, the token's `sub`, never from the path or body. User-scoped resources are addressed as `/api/wallet`, not `/api/wallets/{userId}`.

Where an id is unavoidable (`/api/users/{id}`, and later `/api/bookings/{id}`), a mismatch returns **404, not 403**. That way the API never confirms that another user's id exists.

This is what prevents IDOR/BOLA (OWASP API Security #1). Test: `anotherUsersResourceIs404NotTheirData`.

## Two filter chains
| Path | Accepts | Authority required |
|---|---|---|
| `/internal/**` | service tokens only (service public key; `iss=booking-service`, `aud=rewards-service`) | `SCOPE_rewards:reserve` |
| `/api/**` and the rest | user tokens only (user public key, plus the denylist) | `SCOPE_user` |
| `/api/auth/{register,login,refresh}`, `/actuator/health`, `/info`, `/prometheus`, OpenAPI | anyone | — |

A user token on `/internal` fails signature validation (401). A service token on `/api` also fails (401). A service token with the wrong scope gets 403.

**The test caught a wiring bug.** The user decoder is `@Primary`, so Spring injected it into the internal chain despite the parameter being named `serviceJwtDecoder`. Every service token was rejected with "Invalid signature" until `@Qualifier` was added.

The chains are stateless, and CSRF is disabled: no cookies are used, so a cross-site request cannot attach credentials.

## Keys
`make keys` runs `scripts/gen-keys.sh`, which generates `ops/keys/{user,service}-jwt-{private,public}.pem`. The directory and `*.pem` are gitignored. Each service reads `AUTH_KEYS_DIR` (default `ops/keys`, relative to the repo root).
- With `auth.dev-generate-keys=true`, which tests use, missing files are replaced by ephemeral in-memory keys, with a loud warning.
- Without that flag, a missing key file is a startup error that says "run make keys".

## Break-it checks (done, then restored)
- Removed family revocation on reuse: `refreshRotates...` and `concurrentRefreshes...` failed.
- Removed the denylist validator: `logoutRevokes...` failed.

## curl walkthrough (2026-12-12, real key files, local Compose)
```bash
make keys && make build && make up
java -jar rewards-service/target/rewards-service-0.1.0-SNAPSHOT.jar &
B=localhost:8081
curl -s -X POST $B/api/auth/register -H 'Content-Type: application/json' -d '{"email":"demo@example.test","password":"correct horse battery"}'
#   {"user_id":"01a26b76-..."}
L=$(curl -s -X POST $B/api/auth/login -H 'Content-Type: application/json' -d '{"email":"demo@example.test","password":"correct horse battery"}')
#   {"access_token":"eyJ...","token_type":"Bearer","expires_in":900,"refresh_token":"...","user_id":"01a26b76-..."}
AT=$(echo "$L" | jq -r .access_token); RT=$(echo "$L" | jq -r .refresh_token)
curl -s $B/api/me -H "Authorization: Bearer $AT"
#   {"user_id":"01a26b76-...","email":"demo@example.test","status":"ACTIVE"}
curl -s -X POST $B/api/auth/refresh -H 'Content-Type: application/json' -d "{\"refresh_token\":\"$RT\"}"    # new pair
curl -s -X POST $B/api/auth/refresh -H 'Content-Type: application/json' -d "{\"refresh_token\":\"$RT\"}"    # reuse
#   {"status":401,"error_code":"INVALID_REFRESH_TOKEN",...}
```
Decoded access-token claims: `{"sub":"01a2...","aud":"travel-rewards-api","scope":"user","iss":"travel-rewards","exp":...,"iat":...,"jti":"..."}`. No email.

## Design choices and trade-offs
| Choice | Rejected | When the alternative wins |
|---|---|---|
| Refresh tokens in Postgres | Refresh tokens in Redis | Redis wins for very high refresh rates. Postgres gives durable revocation and atomic rotation under a row lock |
| Strict reuse detection | A grace window for concurrent refreshes | A grace window suits flaky mobile networks that retry refreshes. Strict is simpler and safer |
| Denylist fails open | Fails closed | Fail closed for high-value actions, such as payments or admin. Here the exposure is capped at 15 minutes |
| 404 for other users' ids | 403 | 403 is fine when ids are public, or when existence is not sensitive |
| Service JWT | mTLS or workload identity (SPIFFE) | Always, in production. The JWT keeps the demo runnable on a laptop |
| BCrypt 12 | Argon2id | Argon2id is memory-hard and the modern recommendation. BCrypt is built into Spring Security, with no native dependency |
