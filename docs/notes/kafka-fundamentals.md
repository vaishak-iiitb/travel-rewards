# Kafka fundamentals (S8)

## Topics, partitions, offsets
A topic is a durable, append-only log split into partitions. Each message
gets an offset (its position) within its partition, assigned in arrival
order - ordering is only guaranteed *within* one partition, never across
partitions of the same topic. A consumer reads a partition sequentially by
offset and can rewind/replay by resetting its committed offset, which is
what makes "rebuild rewards from history" (ADR-10's stated reason for
choosing Kafka) possible: nothing is deleted on read.

## Why key by card_id (ADR-12)
`KafkaEventPublisher` uses `card_id` as the Kafka message key. Kafka routes
messages with the same key to the same partition (via a hash of the key),
so every event for one card - AUTHORIZED, CLEARED, REFUNDED, however many
and however the simulator's out-of-order mode shuffled their *emission*
order - lands in one partition and is read by a consumer in exactly the
order they were produced to that partition. This is what lets S9's
transaction state machine trust that redelivery and reordering are the only
anomalies it has to handle at the *application* level (classified as
out-of-order and handled explicitly) - Kafka itself never reorders within
a partition.

The alternative keys considered in ADR-12: `txn_id` (also orders per
transaction, spreads load more evenly, but loses per-card ordering a future
velocity/fraud check would want), `user_id` (aligns with the wallet lock's
granularity, but a heavy card user creates a hot partition), no key at all
(round-robin - breaks ordering entirely, ruled out).

## Consumer groups (why this matters even though S8 has no consumer yet)
A consumer group is Kafka's unit of parallelism: each partition is read by
at most one consumer *within* a group at a time, so a 6-partition topic
supports up to 6 parallel consumers in one group before any of them sit
idle. S10 will add the first real consumer group for
`card.transactions.v1`; S8's choice of 6 partitions is already sized for
that session, not arbitrary.

## Idempotent producer
`KafkaEventPublisher` sets `enable.idempotence=true`. This prevents the
*producer* from creating duplicate messages due to its own internal retries
(a network blip causing a retried send that actually succeeded the first
time) - it does **not** prevent the application-level duplicates
`SpendEventSequenceGenerator`'s `duplicatePct` deliberately injects, which
are a different, intentional kind of duplicate used to prove S10's consumer
dedupe actually works. Both exist in this project on purpose, at different
layers, for different reasons - worth being precise about the distinction
in an interview.

## acks=all
The durability requirement from blueprint 2.2 ("Kafka acks=all"). The
producer waits for every in-sync replica to acknowledge before considering
a send successful - in this single-broker KRaft dev setup there's only one
replica, so `acks=all` is a cheap no-op *today*, but it is the correct
setting to carry into a production topology with real replication, and
setting it now means no config to remember to change later.

## Design choices and trade-offs
| Decision | Chosen | Rejected | Why the alternative would win |
|---|---|---|---|
| Topic setup | Idempotent Java `Admin` client call at simulator startup | A shell script run manually, or Kafka auto-topic-creation | Auto-creation wins for a true throwaway dev sandbox; it hides partition-count/replication mistakes in anything meant to resemble production config |
| Schema enforcement | Hand-rolled validator + committed `.schema.json` docs | A real JSON-Schema validation library | The library wins once its exact Maven coordinates can be verified to resolve - avoided here on principle, not because the library approach is wrong |
| Producer duplicates | Simulator injects *application-level* duplicates via `duplicatePct`, separately from the idempotent producer's *transport-level* dedupe | Rely on `enable.idempotence` alone to represent "duplicates" | Idempotence alone would never give S10 a duplicate to actually detect and dedupe - the two layers test two different things |

## Addendum: the test broker's image differs from the dev-stack's image (fix-up)
`KafkaPublishingIntegrationTest` uses `confluentinc/cp-kafka` via the legacy
`org.testcontainers.containers.KafkaContainer`, while `docker-compose.yml`
runs the official `apache/kafka` KRaft image directly. This was not the
original plan - two consecutive attempts to use the newer
`org.testcontainers.kafka.KafkaContainer` (built specifically for the
`apache/kafka` image) hit genuine, version-specific problems: first an
`asCompatibleSubstituteFor` call that caused Testcontainers to run the
*wrong* vendor's ZooKeeper-based startup script against an image that has
no such script; then, after switching to the correct class, a real bug
where that image's own Docker entrypoint computed `advertised.listeners` as
the non-routable `0.0.0.0`. Rather than keep guessing at a third
workaround, this test uses the pairing Testcontainers' own documentation
has relied on for years - different Kafka packaging, identical protocol
behavior, which is all this test actually needs.
