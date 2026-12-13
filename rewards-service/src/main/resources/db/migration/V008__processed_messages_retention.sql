-- Retention for processed_messages (consumer dedupe): the nightly purge deletes rows older than
-- rewards.jobs.processed-messages-retention (30d) in batches; this index lets each batch find them.
CREATE INDEX idx_processed_messages_processed_at ON processed_messages (processed_at);
