# ADR-16 Saga transport: synchronous REST with idempotency keys

**Decision:** Saga steps call rewards and the payment simulator over synchronous REST, with timeouts. Every call carries an `Idempotency-Key` derived from the saga and the operation (`saga-<id>-<op>`), so a retry is recognized as the same request. Saga state is persisted, so retries can be spread out by `next_retry_at` instead of held in memory.

**Ambiguous outcomes:** a timeout says nothing about whether the remote side acted. The saga retries with the same key. If the retries run out before the pivot, it compensates *including* the uncertain step. The compensation must therefore succeed when the forward action never happened. The payment simulator's void-by-reference does (S14). Rewards' release does not yet: it needs the reservation id, and it refuses EXPIRED reservations (to be fixed in S20).

**Chosen over:**
- Async command/reply over Kafka: it is decoupled and has natural backpressure, but needs reply topics, correlation and timeout handling as more states. Kept as a stretch goal.
- gRPC: a new toolchain for no gain at this scale.

**When the alternative wins:** messaging wins when participants are often down for long periods, or when throughput is high enough that blocking a worker per call matters.
