# ADR-23 Resilience: timeouts, retries, circuit breaker, bulkhead

**Decision:** Every call from booking to rewards or payment goes through `ResilientHttp`, which applies:
- connect 500 ms / read 2 s timeouts;
- Retry: 3 attempts, exponential backoff from 100 ms with 50% jitter, only for unknown or not-attempted outcomes;
- CircuitBreaker: count window 20, at least 10 calls, opens at 50% failures, 10 s open, 3 half-open probes; only those same failures count;
- a semaphore Bulkhead of 10 concurrent calls with a 50 ms wait.

The decoration order is Retry(CircuitBreaker(Bulkhead(call))). Instances are per downstream. All of it uses Resilience4j core modules, configured in code.

**Implementation notes (S20):** Results are classified as Ok, Rejected (4xx, terminal) or Unavailable(maybeExecuted). Every attempt of one saga operation reuses the key `saga-<id>-<op>`. Longer outages are bridged by the saga's persisted `next_retry_at`, not by in-line retries. The client pins HTTP/1.1. Load shedding on booking's own API (429/503 with Retry-After) is not built yet (S25).

**Chosen over:**
- Spring Retry alone: it has no breaker and no bulkhead.
- Hystrix: deprecated.
- Hand-rolled breakers: easy to get half-open and concurrency wrong.
- The Resilience4j Spring Boot starter: annotations and YAML hide the order and the settings, which this project wants visible and unit-testable.

**When the alternative wins:** a service mesh (Envoy/Istio) gives timeouts, retries and outlier detection without code, which pays off with many services in many languages. In-process libraries win when the retry decision depends on domain classification, as it does here (a 409 is an answer, not a failure).

See docs/notes/resilience.md.
