# ADR-14 Consumer idempotency, retry, DLQ

**Decision:** in one DB transaction, insert `processed_messages(consumer, message_id)`, then apply the effect. Only APPLIED commits. Manual offset commit happens after the transaction. The error ladder: 3 in-process retries with backoff and jitter, then the non-blocking retry topics (5s, then 1m), then the DLQ with headers. A snapshot-based replay tool sends DLQ records back. Business-key idempotency (the state machine, ledger `UNIQUE(source_type, source_id)`) stays in place as belt and braces.

**Chosen over:** an in-memory or Redis seen-set, Kafka exactly-once (which covers Kafka to Kafka only), Spring `@RetryableTopic`.

**When the alternative wins:** `@RetryableTopic` wins for purely exception-driven retries with default topic names. Blocking retries win when strict per-key order matters more than throughput and nothing like a state machine can absorb reordering.

**Addendum (retention):** `processed_messages` rows older than 30 days are purged nightly (rewards, 04:00 UTC). The window outlives Kafka retention plus DLQ replay. A redelivery after the purge is still refused by the business-key layer named above (see `docs/notes/consumer-reliability.md`).
