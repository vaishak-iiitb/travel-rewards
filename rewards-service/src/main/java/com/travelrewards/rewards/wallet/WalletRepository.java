package com.travelrewards.rewards.wallet;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Wallet reads/writes. {@link #lockForUpdate} is the concurrency-control seam
 * (ADR-08): {@code SELECT ... FOR UPDATE} takes a row lock on this user's
 * wallet for the rest of the caller's transaction, serializing every
 * operation against the same user's coins - contention only exists per user,
 * so this is cheap in practice. Always call this inside a transaction
 * ({@link WalletService} owns transaction boundaries via
 * {@code TransactionTemplate}); calling it outside one takes no lock at all
 * (Postgres releases a row lock the instant the implicit single-statement
 * transaction ends).
 */
public class WalletRepository {

    private final JdbcClient jdbcClient;
    private final Timer lockWait;

    public WalletRepository(JdbcClient jdbcClient) {
        this(jdbcClient, new SimpleMeterRegistry());
    }

    /**
     * @param meters records {@code rewards.wallet.lock.wait}: how long {@link #lockForUpdate} took. Under
     *               contention that is mostly waiting for another transaction to release this user's row.
     */
    public WalletRepository(JdbcClient jdbcClient, MeterRegistry meters) {
        this.jdbcClient = jdbcClient;
        this.lockWait = Timer.builder("rewards.wallet.lock.wait")
                .description("time to acquire a wallet row lock (SELECT ... FOR UPDATE)")
                .publishPercentileHistogram().register(meters);
    }

    /** Creates the wallet row with zero balances if this is the user's first coin activity. Idempotent. */
    public void ensureWalletRow(UUID userId) {
        jdbcClient.sql("""
                INSERT INTO coin_wallets (user_id, available, reserved, version)
                VALUES (:userId, 0, 0, 0)
                ON CONFLICT (user_id) DO NOTHING
                """)
                .param("userId", userId)
                .update();
    }

    /** Ensures the row exists, then locks it. Must be called inside an active transaction. */
    public Wallet lockForUpdate(UUID userId) {
        ensureWalletRow(userId);
        return lockWait.record(() -> jdbcClient.sql("""
                SELECT user_id, available, reserved, version
                FROM coin_wallets
                WHERE user_id = :userId
                FOR UPDATE
                """)
                .param("userId", userId)
                .query(this::mapRow)
                .single());
    }

    /** Read-only, no lock - for assertions/reporting, not for use inside a credit/reserve/commit flow. */
    public Wallet find(UUID userId) {
        ensureWalletRow(userId);
        return jdbcClient.sql("SELECT user_id, available, reserved, version FROM coin_wallets WHERE user_id = :userId")
                .param("userId", userId)
                .query(this::mapRow)
                .single();
    }

    public void incrementAvailable(UUID userId, long amount) {
        jdbcClient.sql("""
                UPDATE coin_wallets
                SET available = available + :amount, version = version + 1, updated_at = now()
                WHERE user_id = :userId
                """)
                .param("amount", amount)
                .param("userId", userId)
                .update();
    }

    /** Reserve step (ADR-15 TCC): coins move from spendable to held. Guard is defense-in-depth; the caller already checked under the wallet row lock. */
    public void moveAvailableToReserved(UUID userId, long amount) {
        jdbcClient.sql("""
                UPDATE coin_wallets
                SET available = available - :amount, reserved = reserved + :amount, version = version + 1, updated_at = now()
                WHERE user_id = :userId AND available >= :amount
                """)
                .param("amount", amount)
                .param("userId", userId)
                .update();
    }

    /** Release step: a reservation is abandoned, coins become spendable again. */
    public void moveReservedToAvailable(UUID userId, long amount) {
        jdbcClient.sql("""
                UPDATE coin_wallets
                SET available = available + :amount, reserved = reserved - :amount, version = version + 1, updated_at = now()
                WHERE user_id = :userId AND reserved >= :amount
                """)
                .param("amount", amount)
                .param("userId", userId)
                .update();
    }

    /** Commit step: coins leave "reserved" permanently (they already left "available" at reserve time). */
    public void decrementReserved(UUID userId, long amount) {
        jdbcClient.sql("UPDATE coin_wallets SET reserved = reserved - :amount, version = version + 1, updated_at = now() WHERE user_id = :userId AND reserved >= :amount")
                .param("amount", amount)
                .param("userId", userId)
                .update();
    }

    /** Clawback step: coins the user already had (not reserved) are taken back. */
    public void decrementAvailable(UUID userId, long amount) {
        jdbcClient.sql("UPDATE coin_wallets SET available = available - :amount, version = version + 1, updated_at = now() WHERE user_id = :userId AND available >= :amount")
                .param("amount", amount)
                .param("userId", userId)
                .update();
    }

    private Wallet mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        return new Wallet(
                (UUID) rs.getObject("user_id"),
                rs.getLong("available"),
                rs.getLong("reserved"),
                rs.getLong("version"));
    }
}
