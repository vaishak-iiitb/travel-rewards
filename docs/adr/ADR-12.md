# ADR-12 Topics, partition keys, ordering

**Decision:** `card.transactions.v1` is keyed by `card_id` (6 partitions), `rewards.events.v1` by `user_id` (3), `booking.events.v1` by `booking_id` (3). Retry tiers `.retry.5s` and `.retry.1m` mirror the source topic, and the DLQ has 1 partition. Ordering is only needed per key.

**Chosen over:** keying by `txn_id`, keying by `user_id` for card events, no key.

**When the alternative wins:** keying by `txn_id` spreads load better when per-card ordering isn't needed. Keying by `user_id` aligns with the wallet lock, but creates hot partitions for heavy users. Unkeyed round-robin only suits independent events.
