-- Retention for idempotency_keys (ADR-20): the nightly purge deletes COMPLETED keys older than
-- idempotency.retention (default 7d) in batches; this index lets each batch find them without a scan.
-- Plain CREATE INDEX (Flyway runs it in a transaction): fine for this table's size here; on a large
-- live table use CREATE INDEX CONCURRENTLY in a non-transactional migration instead.
CREATE INDEX idx_idempotency_keys_completed_created ON idempotency_keys (created_at) WHERE status = 'COMPLETED';
