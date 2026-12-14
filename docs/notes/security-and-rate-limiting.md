# S25: Rate limiting, security hardening, architecture tests

Everything here protects a simulated system. No real cards, payments or identities are involved, and none of this is a compliance claim (PCI-DSS or otherwise).

## What was built
- **Token bucket in Redis** (`platform-commons` `ratelimit/`):
  - `token_bucket.lua` keeps one hash per bucket, holding `tokens` (a float) and `ts` (ms). In one atomic script it refills for the elapsed time, capped at capacity; takes a token or computes `retry_ms`; writes the state back; and sets the key's TTL to "time to full + 1 s".
  - `RateLimiter.tryAcquire(rule, key, limit, failOpen)` passes the service's injected `Clock` into the script. It counts `ratelimit.decisions{rule,result=allowed|limited|error}`.
  - `RateLimitFilter` runs at order -98, after Spring Security (-100) and `UserIdMdcFilter` (-99), so the JWT subject is known. The first matching rule wins. A limited request gets `429 RATE_LIMITED` with `Retry-After` (seconds, rounded up) and `X-RateLimit-Remaining`. A degraded and denied request gets `503 RATE_LIMITER_UNAVAILABLE` with `Retry-After: 1`.
- **Rules per service** (`RateLimitConfig`, table in ADR-22):
  - rewards: login and register are keyed per IP and fail **closed**; the rest of `/api` is per user and fails open.
  - booking: create-booking is per user; search is per IP; the rest of `/api` is per user. All fail open.
  - Every limit is a property (`<service>.ratelimit.<rule>.burst|per-minute`), and `<service>.ratelimit.enabled=false` turns the filter off. Other tests use that switch; the e2e suite instead raises the limits, because its scenarios test faults, not limits.
- **Security headers:**
  - Spring Security's defaults: `X-Content-Type-Options`, `X-Frame-Options: DENY`, cache control;
  - plus `Referrer-Policy: no-referrer`;
  - plus `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'` on `/api/**` and `/internal/**`. These are JSON APIs, so nothing on them should ever load or frame. Swagger UI is left out so that it still renders.
- **Nginx edge** (`ops/nginx/nginx.conf`, `make edge-up`, compose profile `edge`). One entry point on :8080 that:
  - routes the public `/api` paths to rewards and booking;
  - returns 404 for `/internal`, `/admin`, `/actuator`, `/payments` and API docs;
  - applies a coarse per-IP `limit_req` (20 r/s, with a tighter auth zone) and a connection cap;
  - caps the body at 64 KiB and sets timeouts;
  - hides the server version;
  - **overwrites** `X-Forwarded-For` and passes or mints `X-Correlation-Id`.
- **ArchUnit rules:** one `ArchitectureTest` in commons, rewards, booking and payment. The rules are listed in ADR-25.
- **Dependency scanning:** `mvn -Powasp verify -DskipTests` runs OWASP dependency-check 13.0.0 (aggregate) and fails the build on CVSS >= 7. Suppressions go in `ops/owasp-suppressions.xml`, each with a reason. CI runs it in `.github/workflows/dependency-scan.yml`: weekly, on pom changes, and on demand, with the NVD database cached and `NVD_API_KEY` taken from a secret.
- **Already in place from earlier sessions and checked again:**
  - Bean Validation (`@Valid` on every request body that has fields to validate);
  - secrets from the environment (`AUTH_KEYS_DIR`, `DB_PASSWORD`, `PAYMENT_API_KEY`). The only defaults are local-dev ones, and `.gitignore` covers `ops/keys/`, `*.pem`, `*.key` and `.env*`.

## Algorithms, briefly
| Algorithm | How | Weakness |
|---|---|---|
| Fixed window | counter per (key, minute) | 2x the limit across a boundary (59 s + 61 s) |
| Sliding log | timestamp per request, count those in the window | exact, but memory grows with traffic |
| Sliding window counter | this window's count + the previous one's, weighted | approximate; no explicit burst |
| Leaky bucket | a queue drained at a fixed rate | smooth output, but it adds latency (requests wait) or drops |
| **Token bucket** (chosen) | tokens refill at rate r up to capacity b; a request takes one | allows bursts of b by design, which suits human/API traffic |

A token bucket needs only two numbers per key and answers "when to retry" exactly: the missing tokens divided by the rate.

## OWASP API Security Top 10 (2023): where this codebase stands
- **API1 Object-level authorization:** every user read is scoped by the JWT subject in SQL (`WHERE user_id = :sub`). Another user's booking returns 404, not 403, so ids cannot be probed.
- **API2 Broken authentication:**
  - RS256 with keys outside the repo; 15-minute access tokens; rotating refresh tokens with a reuse check;
  - BCrypt password hashes (strength configurable);
  - login and registration rate-limited per IP and failing closed.
- **API3 Property-level authorization:** responses are explicit records, not entities, so no internal field is serialised by accident. Request records redact their own `toString()` (S24).
- **API4 Unrestricted resource consumption:**
  - token buckets; page-size caps on keyset pagination; the edge body cap and timeouts;
  - Hikari and Tomcat pool bounds; the saga's bulkheads.
- **API5 Function-level authorization:** `/internal/**` needs a service token with the right scope, and the edge does not route it at all. The payment simulator's API key is checked when it is set.
- **API6 Unrestricted access to sensitive business flows:** create-booking is limited to 10/min per user, and holds expire, so seats cannot be hoarded.
- **API7 SSRF:** no endpoint fetches a URL that a user supplies.
- **API8 Security misconfiguration:**
  - security headers; no server version at the edge;
  - actuator not public through the edge; problem+json errors with no stack traces.
- **API9 Improper inventory management:** OpenAPI is generated from the code (`/v3/api-docs`). Topics and events are versioned (`.v1`).
- **API10 Unsafe consumption of APIs:** downstream calls (`ResilientHttp`) have timeouts, retries only when idempotent, circuit breakers and bulkheads; an unexpected status is a failure the saga classifies, never a success.

## Design choices and trade-offs
- **Lua script rather than Bucket4j.** A check is a single atomic round trip, the script is short enough to read in a review, and it adds no dependency. Bucket4j would bring a choice of strategies (CAS or Lua) and more knobs that this system does not need. Atomicity is what matters. The break-it replaced the script with a Java read-modify-write: with 50 concurrent callers it let 50 of 50 through instead of 10.
- **Time passed in from the caller, not Redis `TIME`.** Tests can then move the clock: "refill after 60 s" runs in milliseconds. The cost is that instances with skewed clocks share a bucket. The script ignores time that goes backwards (`max(0, now - ts)`, and `ts` never decreases), so a lagging clock can only under-refill; it can never mint tokens (`aCallerWhoseClockIsBehindCannotMintTokens`). A clock that runs ahead refills early, by the size of the skew. NTP keeps that to milliseconds, which is negligible against per-minute limits.
- **Fail-open by default, fail-closed for authentication.** The reasoning is in ADR-22. The limiter is not on any invariant's path, so failing open never risks money or seats.
- **The limit runs after authentication.** Per-user keys need the subject. The cost is that an unauthenticated flood still pays for JWT verification. Nginx's per-IP `limit_req` is the cheap first line for that, and verification uses only a cached public key.
- **The edge overwrites `X-Forwarded-For`; it does not append.** The live check found this. With `$proxy_add_x_forwarded_for` and `server.forward-headers-strategy=native`, Tomcat trusts private and loopback proxies, and through Docker Desktop every client arrives from the bridge address (172.18.0.1). A client-supplied `X-Forwarded-For: 203.0.113.9` therefore became the limiter key: the per-IP login limit could be dodged by changing a header. The outermost proxy now sets the header to `$remote_addr`. Two cautions:
  - Set `SERVER_FORWARD_HEADERS_STRATEGY=native` only when the services can be reached **only** through the edge. Otherwise a client on a trusted network can spoof the header directly.
  - Behind a further load balancer, Nginx would need `set_real_ip_from` for that hop instead.
- **The edge's and the services' headers.** Both send security headers, so the edge hides the upstream copies and adds its own. Each header then appears once, including on the edge's own 404, 413 and 429 responses. The services keep theirs for direct access (development and tests).
- **ArchUnit core rather than its JUnit engine** (ADR-25 deviation). The engine ran zero rules under Boot 3.5's JUnit Platform, and only a planted violation showed it. A rule suite that cannot fail is worse than none, so the break-it was done for the harness as well as for the rules.
- **The dependency scan stays out of `ci.yml`.** A CVE published overnight would otherwise turn every unrelated push red, and the NVD download is slow. It runs on a schedule and whenever dependencies change.

## Tests
- `RateLimiterTest` (commons, Redis Testcontainer, 6):
  - burst then wait; keys independent; refill capped;
  - a lagging clock cannot mint tokens;
  - 50 threads behind a `CyclicBarrier` take exactly 10 tokens;
  - Redis down follows the policy and the decision is marked degraded.
- Booking `RateLimitIntegrationTest` (4):
  - one user's 11th booking gets 429 with `Retry-After: 60`, while another user is unaffected; refill works after the clock moves;
  - search is limited per IP;
  - the security headers are present;
  - with Redis stopped, bookings are still accepted (fail open).
- Rewards `LoginRateLimitIntegrationTest` (2): the 4th login from one address gets 429, even with the right password, and succeeds after `Retry-After`; with Redis stopped, login gets 503 `RATE_LIMITER_UNAVAILABLE` (fail closed).
- `ArchitectureTest`: commons 5, rewards 7, booking 7, payment 7.
- Break-its:
  - the non-atomic bucket let 50 of 50 through;
  - login set to fail open made the 503 test fail;
  - a planted `Instant.now()` failed `noWallClockReads`;
  - the cycle rule caught the real `cache` <-> `flights` cycle.
- Edge (manual, 2026-12-13, against the real jars), each verified with curl:
  - register and search pass;
  - `/internal` and `/actuator` return 404; a 70 KB body returns 413;
  - the service's login 429 reaches the client;
  - the correlation id passes through;
  - each security header appears once;
  - a spoofed `X-Forwarded-For` is ignored after the fix.
  - `nginx -t` runs inside `make edge-up`.

## Limitations
- The OWASP scan has not been run to completion locally: it needs the NVD download, about an hour without an API key. The profile was dry-run, and it fails only at the expected "no NVD data" step. The first CI run will produce the first report.
- No TLS anywhere locally. Production would terminate TLS at the edge, and could use mTLS between services instead of service JWTs (docs/notes/auth-jwt.md).
- There is no limit on `/internal/**`, and no spend-velocity limit, because spend events are simulated.
- The limits are per instance of a *rule*, not adaptive: there is no load shedding driven by latency.
