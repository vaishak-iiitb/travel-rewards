package com.travelrewards.rewards.ledger;

import com.travelrewards.commons.id.Ids;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Get-or-create for {@code ledger_accounts}, keyed by the unique {@code code}
 * column (e.g. {@code "USER:<uuid>:COINS"}, {@code "SYS:REWARDS_EXPENSE"}).
 * Same insert-then-select-on-conflict shape as {@code IdempotencyService} and
 * {@code OutboxRepository} in platform-commons, kept consistent on purpose:
 * one pattern for "give me the row for this natural key, creating it on
 * first use" everywhere in the codebase.
 */
public class LedgerAccountRepository {

    private final JdbcClient jdbcClient;
    private final Clock clock;

    public LedgerAccountRepository(JdbcClient jdbcClient, Clock clock) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    /** userId is null for system accounts. */
    public LedgerAccount getOrCreate(String code, AccountType type, UUID userId) {
        UUID newId = Ids.newId(clock);
        jdbcClient.sql("""
                INSERT INTO ledger_accounts (id, code, type, user_id)
                VALUES (:id, :code, :type, :userId)
                ON CONFLICT (code) DO NOTHING
                """)
                .param("id", newId)
                .param("code", code)
                .param("type", type.name())
                .param("userId", userId)
                .update();

        return jdbcClient.sql("SELECT id, code, type, user_id FROM ledger_accounts WHERE code = :code")
                .param("code", code)
                .query((rs, rowNum) -> new LedgerAccount(
                        (UUID) rs.getObject("id"),
                        rs.getString("code"),
                        AccountType.valueOf(rs.getString("type")),
                        (UUID) rs.getObject("user_id")))
                .single();
    }

    public LedgerAccount userCoinsAccount(UUID userId) {
        return getOrCreate(LedgerAccount.userCoinsCode(userId), AccountType.LIABILITY, userId);
    }

    public LedgerAccount systemAccount(String code, AccountType type) {
        return getOrCreate(code, type, null);
    }
}
