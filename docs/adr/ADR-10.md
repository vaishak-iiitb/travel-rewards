# ADR-10 Messaging backbone: Apache Kafka (KRaft)

**Decision:** Kafka carries:
- card spend events (`card.transactions.v1`, with retry tiers and a DLQ, ADR-14);
- rewards events (`rewards.events.v1`);
- booking outcomes (`booking.events.v1`).

Locally it runs as a single KRaft broker (`apache/kafka:3.9.0`); tests use Testcontainers `cp-kafka:7.6.1`. Delivery is at-least-once everywhere. The system claims an exactly-once **effect** through idempotent consumers (dedupe table plus business keys) and the transactional outbox (ADR-13). It never claims exactly-once delivery.

**Chosen over:**
- RabbitMQ: no log or replay, and weaker ordering across consumers.
- Redis Streams: weaker durability by default.
- SQS/SNS: cloud-only.
- REST only: no decoupling, no replay, no backpressure.

**When the alternative wins:** work queues with per-message acknowledgement, routing and priorities, and no need for replay (RabbitMQ). Small systems where one more stateful component costs more than the decoupling is worth.

**Measured:** one rewards instance consumed 10,000 card events in 30.5 s (328 events/s) on a laptop (docs/benchmarks.md).

See docs/notes/kafka-fundamentals.md.
