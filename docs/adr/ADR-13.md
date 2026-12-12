# ADR-13 Reliable event publishing

**Decision:** a transactional outbox, plus a polling publisher (`OutboxPublisher`, S11). The event row is written in the business transaction. The publisher sends batches in `id` order with synchronous acks, using `FOR UPDATE SKIP LOCKED` and a transaction-scoped advisory lock so only one instance is active at a time. Delivery is at least once. Published rows are cleaned up after 7 days.

**Chosen over:** naive dual write, Kafka transactions, 2PC/XA, listen-to-yourself.

**When the alternative wins:** CDC (Debezium) wins at high volume, or when strict commit-order publishing and low latency matter. It reads the WAL, so it needs no polling and has no BIGSERIAL commit-order gap. The cost is operating Kafka Connect plus a replication slot.
