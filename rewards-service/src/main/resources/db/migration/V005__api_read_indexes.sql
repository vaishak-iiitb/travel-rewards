-- S13: indexes for the user-facing read API (keyset pagination, no N+1).

-- Statement: WHERE account_id = ? AND id < ? ORDER BY id DESC. Replaces the single-column index,
-- which forced a sort of every entry the account ever had.
CREATE INDEX idx_entries_account_id ON ledger_entries(account_id, id);
DROP INDEX idx_entries_account;

-- Transactions: WHERE user_id = ? AND (authorized_at, id) < (?, ?) ORDER BY authorized_at DESC, id DESC.
-- The id column makes the order total, so a page boundary never splits or repeats equal timestamps.
CREATE INDEX idx_txn_user_time_id ON card_transactions(user_id, authorized_at DESC, id DESC);
DROP INDEX idx_txn_user_time;

-- Coins earned per transaction, summed per page row.
CREATE INDEX idx_earn_decisions_txn ON earn_decisions(card_transaction_id);
