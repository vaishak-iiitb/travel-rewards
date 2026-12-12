package com.travelrewards.rewards.api;

import com.travelrewards.rewards.ledger.LedgerAccount;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Read-only queries behind the user API. Deliberately separate from the write-side repositories:
 * those create rows on first touch (wallet row, ledger account), which a GET must never do, and
 * these return API-shaped rows in one query each (no per-row follow-up queries).
 */
public class RewardsReadRepository {

    public record WalletRow(long available, long reserved) {}

    public record LotRow(UUID lotId, long original, long remaining, Instant earnedAt, Instant expiresAt) {}

    public record EntryRow(long entryId, UUID journalId, String type, String reference, String direction,
                           long amount, Instant postedAt) {}

    public record TxnRow(UUID transactionId, String externalTxnId, String merchantName, String mcc, String category,
                         long amountPaise, String currency, String status, Instant authorizedAt, Instant clearedAt,
                         long coinsEarned) {}

    private final JdbcClient jdbc;

    public RewardsReadRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Zero balances for a user who has never earned (no wallet row yet). */
    public WalletRow wallet(UUID userId) {
        return jdbc.sql("SELECT available, reserved FROM coin_wallets WHERE user_id = :u")
                .param("u", userId)
                .query((rs, n) -> new WalletRow(rs.getLong("available"), rs.getLong("reserved")))
                .optional()
                .orElse(new WalletRow(0, 0));
    }

    /** Coins in lots that are still spendable now but expire before {@code before}. */
    public long expiringBetween(UUID userId, Instant now, Instant before) {
        Long sum = jdbc.sql("""
                SELECT COALESCE(SUM(remaining), 0) FROM coin_lots
                WHERE user_id = :u AND remaining > 0 AND expires_at > :now AND expires_at <= :before
                """)
                .param("u", userId).param("now", Timestamp.from(now)).param("before", Timestamp.from(before))
                .query(Long.class).single();
        return sum == null ? 0 : sum;
    }

    /** Lots in FEFO order: the order a redemption consumes them. */
    public List<LotRow> lots(UUID userId, boolean includeEmpty, int limit) {
        return jdbc.sql("""
                SELECT id, original, remaining, earned_at, expires_at FROM coin_lots
                WHERE user_id = :u AND (:all OR remaining > 0)
                ORDER BY expires_at, id
                LIMIT :limit
                """)
                .param("u", userId).param("all", includeEmpty).param("limit", limit)
                .query((rs, n) -> new LotRow((UUID) rs.getObject("id"), rs.getLong("original"), rs.getLong("remaining"),
                        rs.getTimestamp("earned_at").toInstant(), rs.getTimestamp("expires_at").toInstant()))
                .list();
    }

    /** Newest first. {@code beforeEntryId} null = first page. Returns up to {@code limit} rows. */
    public List<EntryRow> statement(UUID userId, Long beforeEntryId, int limit) {
        String sql = """
                SELECT e.id, e.journal_id, j.source_type, j.source_id, e.direction, e.amount, j.created_at
                FROM ledger_entries e
                JOIN ledger_journals j ON j.id = e.journal_id
                WHERE e.account_id = (SELECT id FROM ledger_accounts WHERE code = :code)
                """ + (beforeEntryId == null ? "" : " AND e.id < :before") + """

                ORDER BY e.id DESC
                LIMIT :limit
                """;
        JdbcClient.StatementSpec spec = jdbc.sql(sql)
                .param("code", LedgerAccount.userCoinsCode(userId))
                .param("limit", limit);
        if (beforeEntryId != null) {
            spec = spec.param("before", beforeEntryId);
        }
        return spec.query((rs, n) -> new EntryRow(rs.getLong("id"), (UUID) rs.getObject("journal_id"),
                        rs.getString("source_type"), rs.getString("source_id"), rs.getString("direction"),
                        rs.getLong("amount"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    /** Newest first by authorization time; {@code after} null = first page. */
    public List<TxnRow> transactions(UUID userId, Cursor.TxnKey after, int limit) {
        String sql = """
                SELECT t.id, t.external_txn_id, t.merchant_name, t.mcc, t.category, t.amount_paise, t.currency,
                       t.status, t.authorized_at, t.cleared_at,
                       COALESCE((SELECT SUM(d.coins) FROM earn_decisions d WHERE d.card_transaction_id = t.id), 0) AS coins
                FROM card_transactions t
                WHERE t.user_id = :u
                """ + (after == null ? "" : " AND (t.authorized_at, t.id) < (:at, :id)") + """

                ORDER BY t.authorized_at DESC, t.id DESC
                LIMIT :limit
                """;
        JdbcClient.StatementSpec spec = jdbc.sql(sql).param("u", userId).param("limit", limit);
        if (after != null) {
            spec = spec.param("at", Timestamp.from(after.authorizedAt())).param("id", after.id());
        }
        return spec.query((rs, n) -> new TxnRow((UUID) rs.getObject("id"), rs.getString("external_txn_id"),
                        rs.getString("merchant_name"), rs.getString("mcc"), rs.getString("category"),
                        rs.getLong("amount_paise"), rs.getString("currency"), rs.getString("status"),
                        instant(rs.getTimestamp("authorized_at")), instant(rs.getTimestamp("cleared_at")),
                        rs.getLong("coins")))
                .list();
    }

    public boolean userExists(UUID userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM users WHERE id = :u)").param("u", userId)
                .query(Boolean.class).single();
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }
}
