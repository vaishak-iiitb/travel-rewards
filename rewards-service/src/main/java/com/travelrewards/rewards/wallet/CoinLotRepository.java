package com.travelrewards.rewards.wallet;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public class CoinLotRepository {

    private final JdbcClient jdbcClient;

    public CoinLotRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(CoinLot lot) {
        // Bind as java.sql.Timestamp, not java.time.Instant: every JDBC driver
        // (including pgjdbc) unambiguously maps Timestamp to timestamptz via
        // the standard setTimestamp/setObject(Timestamp) path, whereas
        // generic setObject(Instant) support has varied across pgjdbc
        // versions - not worth the risk on an untested binding.
        jdbcClient.sql("""
                INSERT INTO coin_lots (id, user_id, original, remaining, earned_at, expires_at, source_journal_id)
                VALUES (:id, :userId, :original, :remaining, :earnedAt, :expiresAt, :sourceJournalId)
                """)
                .param("id", lot.id())
                .param("userId", lot.userId())
                .param("original", lot.original())
                .param("remaining", lot.remaining())
                .param("earnedAt", Timestamp.from(lot.earnedAt()))
                .param("expiresAt", Timestamp.from(lot.expiresAt()))
                .param("sourceJournalId", lot.sourceJournalId())
                .update();
    }

    /** Used by {@link WalletService#credit} to make crediting idempotent: a lot already exists for this journal means this credit was already applied. */
    public boolean existsBySourceJournalId(UUID journalId) {
        Integer count = jdbcClient.sql("SELECT COUNT(*)::int FROM coin_lots WHERE source_journal_id = :journalId")
                .param("journalId", journalId)
                .query(Integer.class)
                .single();
        return count != null && count > 0;
    }

    /** sum(remaining) across all lots for a user, expired or not - the raw figure {@code wallet.available} must equal after every credit in S5 (expiry, which zeroes remaining on expired lots, arrives in S11). */
    public long sumRemaining(UUID userId) {
        Long sum = jdbcClient.sql("SELECT COALESCE(SUM(remaining), 0) FROM coin_lots WHERE user_id = :userId")
                .param("userId", userId)
                .query(Long.class)
                .single();
        return sum == null ? 0L : sum;
    }

    public int countForUser(UUID userId) {
        Integer count = jdbcClient.sql("SELECT COUNT(*)::int FROM coin_lots WHERE user_id = :userId")
                .param("userId", userId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    /** FEFO order (earliest-expiring first) for lots with coins left - the order S6's redemption will consume them in. */
    public List<CoinLot> expiringSoon(UUID userId, Instant before) {
        return jdbcClient.sql("""
                SELECT id, user_id, original, remaining, earned_at, expires_at, source_journal_id
                FROM coin_lots
                WHERE user_id = :userId AND remaining > 0 AND expires_at < :before
                ORDER BY expires_at, id
                """)
                .param("userId", userId)
                .param("before", Timestamp.from(before))
                .query(this::mapRow)
                .list();
    }

    /**
     * Locks every unexpired lot with coins left, in FEFO order, for the
     * duration of the caller's transaction. {@link ReservationService#reserve}
     * and {@link ReservationService#clawback} call this (always AFTER
     * locking the wallet row - see {@code WalletRepository.lockForUpdate} and
     * the lock-order note in docs/notes/wallet-and-lots.md) so that two
     * concurrent operations for the same user can never both see - and both
     * try to spend - the same remaining coins in a lot.
     */
    public List<CoinLot> lockUnexpiredFefo(UUID userId, Instant now) {
        return jdbcClient.sql("""
                SELECT id, user_id, original, remaining, earned_at, expires_at, source_journal_id
                FROM coin_lots
                WHERE user_id = :userId AND remaining > 0 AND expires_at > :now
                ORDER BY expires_at, id
                FOR UPDATE
                """)
                .param("userId", userId)
                .param("now", Timestamp.from(now))
                .query(this::mapRow)
                .list();
    }

    /** Permanently removes coins from a lot (reservation, or clawback). Conditional guard is defense-in-depth; the CHECK constraint is the last line. */
    public void decrementRemaining(UUID lotId, long amount) {
        jdbcClient.sql("UPDATE coin_lots SET remaining = remaining - :amount WHERE id = :id AND remaining >= :amount")
                .param("amount", amount)
                .param("id", lotId)
                .update();
    }

    /** Restores coins to a lot (a released reservation). Guarded so a restore can never push remaining past original. */
    public void incrementRemaining(UUID lotId, long amount) {
        jdbcClient.sql("UPDATE coin_lots SET remaining = remaining + :amount WHERE id = :id AND remaining + :amount <= original")
                .param("amount", amount)
                .param("id", lotId)
                .update();
    }

    private CoinLot mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CoinLot(
                (UUID) rs.getObject("id"),
                (UUID) rs.getObject("user_id"),
                rs.getLong("original"),
                rs.getLong("remaining"),
                rs.getTimestamp("earned_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant(),
                (UUID) rs.getObject("source_journal_id"));
    }
}
