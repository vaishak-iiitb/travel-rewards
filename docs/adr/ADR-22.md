# ADR-22 Rate limiting: Redis token bucket, policy per endpoint

**Decision:** API rate limits are token buckets in Redis, shared by every instance of a service. One Lua script reads, refills, takes a token and writes back, so a check is atomic. The time comes from the service's injected `Clock`, passed into the script (`platform-commons` `ratelimit/`). Each service declares its rules in a `RateLimitConfig`, and the first matching rule wins. A rule has a method, a path pattern, a key (the JWT subject, or the client IP for anonymous endpoints), a capacity plus a refill rate, and a policy for when Redis is unavailable:

| Service | Rule | Key | Limit | Redis down |
|---|---|---|---|---|
| rewards | `POST /api/auth/login` | client IP | burst 10, 10/min | **fail closed** (503) |
| rewards | `POST /api/auth/register` | client IP | burst 5, 5/min | **fail closed** (503) |
| rewards | other `/api/**` | user | burst 120, 1200/min | fail open |
| booking | `POST /api/bookings` | user | burst 10, 10/min | fail open |
| booking | `GET /api/flights/search` | client IP | burst 60, 600/min | fail open |
| booking | other `/api/**` | user | burst 120, 1200/min | fail open |

A limited request gets `429 RATE_LIMITED` with `Retry-After` in seconds, rounded up. A fail-closed rule with Redis down gets `503 RATE_LIMITER_UNAVAILABLE`. Service-to-service `/internal/**` is not limited: the saga's bulkhead and backoff already bound it. Nginx at the edge (`ops/nginx/nginx.conf`) adds a coarse per-IP `limit_req` in front of the services. It does not replace these rules.

**The fail-open or fail-closed policy:** the limiter protects capacity; it does not enforce correctness. The six invariants are enforced in Postgres whatever the limiter decides. So most rules fail open: a Redis outage should not turn into an API outage. Login and registration fail closed. They are where unlimited attempts cost the most (credential stuffing, password guessing, mass sign-ups), and a short login outage is the cheaper failure. The blueprint's "fail-closed for fraud" concerned spend-velocity checks. Those are not built here: spend events come from the simulator and nothing declines them.

**Chosen over:**
- Bucket4j: the same algorithm, plus a dependency and its Redis integration. The script is about 30 lines, and its tests pin the behaviour.
- Fixed window: lets through twice the limit across a window boundary.
- A sliding-window log: exact, but stores one entry per request.
- A sliding-window counter: close to exact, but cannot express bursts.
- In-memory buckets per instance: the effective limit grows with the number of instances.
- Nginx `limit_req` only: it cannot see the JWT subject, so it cannot limit per user or vary by business rule.

**When the alternative wins:** an API gateway with built-in quotas (Envoy, Kong, a cloud gateway) once there are many services. Also a local in-memory pre-check in front of Redis when the Redis round trip (about one RTT per request) matters at high request rates.

See docs/notes/security-and-rate-limiting.md.
