# Calling other services without catching their failures (S20)

From S21 on, the saga calls rewards (reserve, commit, release) and the payment simulator (authorize, capture, void). This note covers the client side: how long to wait, when to try again, when to stop asking, and how to keep one slow dependency from taking the other down with it. Code: `booking/clients`. Tests: `ResilientClientsTest` (WireMock).

## Hexagonal shape

The saga depends on two **ports**, `RewardsClient` and `PaymentClient`. These are plain interfaces that speak in saga terms, such as `reserve(user, coins, bookingRef, key)`. The **adapters** (`HttpRewardsClient`, `HttpPaymentClient`) translate those calls to REST, and both share `ResilientHttp`, one instance per downstream.

Saga steps can therefore be tested with in-memory fakes, and the HTTP behaviour, including every failure mode, is tested once against WireMock.

## What a call returns

Every call ends as one of three `RemoteResult`s. The saga needs exactly this distinction (ADR-16):

| Result | Means | Examples | The saga then |
|---|---|---|---|
| `Ok(value)` | It happened, or the other side gave a business answer | 2xx; 402 with a DECLINED payment | moves on (or fails the step on DECLINED) |
| `Rejected(status, code)` | It definitively did not happen; retrying will not help | 409 `INSUFFICIENT_BALANCE`, 404, 422 | fails the step, and compensates if before the pivot |
| `Unavailable(reason, maybeExecuted)` | Unknown, or never attempted | timeout, 5xx, connection reset, refused, circuit open, bulkhead full | retries later, and treats the step as uncertain if retries run out |

`maybeExecuted` is false only when the request provably never reached the other side: the connection was refused, the connect itself timed out, the circuit was open or the bulkhead was full before any attempt.

A read timeout or a connection reset mid-response could have happened after the work was done, so they count as maybe executed. This flag is sticky across in-line retries. If attempt 1 times out and the breaker then opens before attempt 2, the result is still "maybe executed". Losing that would let the saga skip compensating something that happened.

## Timeouts

Connect 500 ms, read 2 s (ADR-23). A missing timeout is a latent outage: one hung dependency eventually holds every worker thread.

The JDK client is pinned to HTTP/1.1. By default it attempts an h2c upgrade on plain `http://`, and against WireMock's server that failed every call with `RST_STREAM`; the services speak HTTP/1.1 anyway.

Spring's JDK client reports a read timeout as either `ResourceAccessException` or a bare `CancellationException`, depending on timing (the S17 test fix). Both are caught here as "maybe executed".

## Retries: in line and in the saga

- **In line**: up to 3 attempts, with exponential backoff from 100 ms doubling and 50% randomization (Resilience4j `ofExponentialRandomBackoff`). Only `Unavailable` failures are retried: 5xx, 408, 429, I/O, and 409 `IDEMPOTENCY_KEY_IN_PROGRESS`, which means our previous attempt is still running there. A 4xx is never retried.
- **Every attempt carries the same `Idempotency-Key`**: `saga-<sagaId>-<op>`, attempt-independent. Rewards and payment therefore see one request, however many times it arrives. The natural keys `booking_ref` and `merchant_ref` (the booking id) back this up on the server side.
- **In the saga** (S19): after the in-line attempts, the step reports Retry and the saga reschedules itself with its own backoff (1 s doubling, capped, with jitter). Long outages are bridged by `next_retry_at`, not by a thread sleeping.

**Retry amplification.** Retries multiply: 3 in line × 3 saga attempts = 9 requests per step before compensation. If several layers each retried 3 times, one user action could become 3ⁿ requests against a struggling service, which is how a small blip turns into a retry storm (a *metastable failure*: the overload sustains itself after the trigger is gone). Three things keep this bounded here:
- Only the client layer retries in line. The orchestrator's attempts are spaced seconds apart, not milliseconds.
- The circuit breaker stops in-line retries entirely once a dependency is clearly down.
- Jitter spreads out the sagas that failed together (avoiding the *thundering herd*).

## Circuit breaker

The breaker is count-based over the last 20 calls, needs at least 10 recorded, and opens at 50% failures. It stays OPEN for 10 s, then HALF_OPEN lets 3 trial calls through. If they succeed it closes; if they fail it opens again.
- **Only `Unavailable` failures count.** A stream of 409 `INSUFFICIENT_BALANCE` is rewards working correctly, and must not open the breaker. The test sends ten 4xx responses and the breaker stays CLOSED.
- **While OPEN, calls fail immediately** with `Unavailable("circuit open", maybeExecuted=false)`, and nothing is sent. This is the breaker's value: no thread waits 2 s on a dependency known to be down, and the dependency gets room to recover instead of a queue of retries. The test shows 4 failed requests, the breaker OPEN, the next call failing fast with 0 requests sent, then after the open window 3 successes closing it.
- A state-transition counter, `booking.client.breaker.transition{client,to}`, makes openings visible.

## Bulkhead

The bulkhead is a semaphore of 10 concurrent calls per downstream; a caller waits at most 50 ms for a slot. A slow payment gateway can then occupy at most 10 of our threads, never all of them, so rewards calls (with their own bulkhead) carry on.
- **The test:** payment hangs for 1.5 s with 2 slots. 6 concurrent authorizations give 2 that go through and 4 turned away at once (`bulkhead full`, `maybeExecuted=false`). Meanwhile 5 rewards calls complete in well under a second.
- **The decoration order** is `Retry(CircuitBreaker(Bulkhead(call)))`. A retry sleeps outside the bulkhead, so it never holds a slot while waiting. A full bulkhead does not count as a breaker failure, because it is our own limit, not the downstream's health.

## Backpressure

Each refusal so far happens at our edge, before any work is done:
- the bulkhead turns away excess calls;
- the breaker fails fast;
- the saga's `next_retry_at` defers work instead of queueing it in memory.

On the server side, the payment simulator answers 503 under chaos before doing any work. Booking's own API does not yet shed load (no 429/503 with `Retry-After`); this is listed for S25.

## Break-it checks (done, restored)

- **Bulkhead removed**: all 6 slow payment calls were admitted (expected 2), so a slow gateway could have tied up every thread.
- **4xx classified as retryable**: 409 `INSUFFICIENT_BALANCE` became `Unavailable` after 3 requests, and would have counted against the breaker.

## Design choices and trade-offs

- **Resilience4j over hand-rolling, and over Spring Retry.** Spring Retry has no breaker or bulkhead. Hand-rolled breakers tend to get half-open wrong. Using the core modules programmatically, without the Spring Boot starter, keeps every setting visible in one class and testable without a context.
- **Semaphore bulkhead, not a thread pool.** The calls are blocking and short-lived, and a semaphore caps concurrency without another pool to size. A thread-pool bulkhead would also give timeouts on callers, but the HTTP read timeout already does that.
- **Per-downstream instances.** Rewards and payment fail independently, so each has its own breaker and bulkhead. One shared instance would let a payment outage open the breaker for rewards too.
- **WireMock (standalone, test scope) for the failure modes.** It can delay, reset connections, run stateful scenarios and verify headers. The standalone jar shades its Jetty, so it does not fight Spring Boot's dependencies. The S18 wallet client test kept its tiny JDK `HttpServer` stub, which is enough for that one endpoint.
- **The breaker settings are defaults, not tuned values.** 50% over 20 calls and 10 s open are the ADR-23 starting points. No load test has measured whether they are right for this system; S26 measures before anyone tunes.
