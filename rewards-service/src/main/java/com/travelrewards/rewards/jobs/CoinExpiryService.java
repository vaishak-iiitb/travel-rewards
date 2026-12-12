package com.travelrewards.rewards.jobs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.commons.outbox.OutboxRecord;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.rewards.CoinsExpiredPayload;
import com.travelrewards.events.rewards.RewardsEventTypes;
import com.travelrewards.rewards.ledger.AccountType;
import com.travelrewards.rewards.ledger.Entry;
import com.travelrewards.rewards.ledger.Journal;
import com.travelrewards.rewards.ledger.LedgerAccount;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.wallet.WalletRepository;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Coin expiry job (FR-R6, ADR-07). For each user with due lots, ONE
 * transaction (lock order as everywhere: wallet row, then lot rows):
 * <ol>
 *   <li>lock the wallet, then lock that user's lots with {@code remaining > 0 AND expires_at <= now};</li>
 *   <li>post an EXPIRE journal: debit USER:x:COINS, credit SYS:EXPIRED;</li>
 *   <li>set those lots' remaining to 0 and decrement wallet.available;</li>
 *   <li>append a {@code rewards.coins.expired} outbox event.</li>
 * </ol>
 * Reserved coins are never expired: a reservation's coins were already
 * taken out of lot.remaining by FEFO allocation, so they are not in
 * {@code remaining}. If such a reservation is released after its lot
 * expired, the coins return to that lot and the next run expires them.
 *
 * <p><b>Idempotency</b> comes from row state, not from the journal key:
 * {@code remaining > 0} is re-checked under the lot lock, and zeroed in the
 * same transaction. A re-run or a concurrent second job finds nothing to do.
 * The journal source id is unique per run ("expire:" + a UUIDv7) because the
 * same lot can legitimately expire twice (released-after-expiry, above).
 */
public class CoinExpiryService {

    public static final String EXPIRED_ACCOUNT_CODE = "SYS:EXPIRED";

    private final JdbcClient jdbc;
    private final WalletRepository wallets;
    private final LedgerService ledger;
    private final LedgerAccountRepository accounts;
    private final OutboxRepository outbox;
    private final Clock clock;
    private final TransactionTemplate tx;

    public CoinExpiryService(JdbcClient jdbc, WalletRepository wallets, LedgerService ledger,
                             LedgerAccountRepository accounts, OutboxRepository outbox, Clock clock, DataSource dataSource) {
        this.jdbc = jdbc;
        this.wallets = wallets;
        this.ledger = ledger;
        this.accounts = accounts;
        this.outbox = outbox;
        this.clock = clock;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public record Result(int users, long coins) {}

    /** Expires due lots for up to {@code maxUsers} users. Call repeatedly until it returns 0 users. */
    public Result expireDue(int maxUsers) {
        Instant now = clock.instant();
        List<UUID> users = jdbc.sql("""
                SELECT DISTINCT user_id FROM coin_lots
                WHERE remaining > 0 AND expires_at <= :now
                LIMIT :limit
                """)
                .param("now", Timestamp.from(now)).param("limit", maxUsers)
                .query((rs, n) -> (UUID) rs.getObject(1)).list();
        long coins = 0;
        int affected = 0;
        for (UUID user : users) {
            Long expired = tx.execute(status -> expireUser(user, now));
            if (expired != null && expired > 0) {
                coins += expired;
                affected++;
            }
        }
        return new Result(affected, coins);
    }

    private long expireUser(UUID userId, Instant now) {
        LedgerAccount userAccount = accounts.userCoinsAccount(userId);
        LedgerAccount expiredAccount = accounts.systemAccount(EXPIRED_ACCOUNT_CODE, AccountType.CONTRA);
        wallets.lockForUpdate(userId);

        record DueLot(UUID id, long remaining) {}
        List<DueLot> lots = jdbc.sql("""
                SELECT id, remaining FROM coin_lots
                WHERE user_id = :u AND remaining > 0 AND expires_at <= :now
                ORDER BY expires_at, id
                FOR UPDATE
                """)
                .param("u", userId).param("now", Timestamp.from(now))
                .query((rs, n) -> new DueLot((UUID) rs.getObject("id"), rs.getLong("remaining")))
                .list();
        List<UUID> lotIds = lots.stream().map(DueLot::id).toList();
        long total = lots.stream().mapToLong(DueLot::remaining).sum();
        if (total == 0) {
            return 0;
        }

        String sourceId = "expire:" + Ids.newId(clock);
        ledger.post(new Journal("EXPIRE", sourceId, List.of(
                Entry.debit(userAccount.id(), total),
                Entry.credit(expiredAccount.id(), total))));
        jdbc.sql("UPDATE coin_lots SET remaining = 0 WHERE id IN (:ids)").param("ids", lotIds).update();
        int updated = jdbc.sql("""
                UPDATE coin_wallets SET available = available - :n, version = version + 1, updated_at = now()
                WHERE user_id = :u AND available >= :n
                """).param("n", total).param("u", userId).update();
        if (updated != 1) {
            throw new IllegalStateException("wallet of " + userId + " has fewer available coins than its due lots ("
                    + total + "): invariant 3 already broken, refusing to expire");
        }
        appendEvent(userId, total, lotIds.size(), now);
        return total;
    }

    private void appendEvent(UUID userId, long coins, int lots, Instant now) {
        UUID eventId = Ids.newId(clock);
        EventEnvelope<CoinsExpiredPayload> envelope = new EventEnvelope<>(eventId, RewardsEventTypes.COINS_EXPIRED, 1,
                now, "coin_wallet", userId.toString(), null, null, "rewards-service",
                new CoinsExpiredPayload(userId, coins, lots, now));
        try {
            outbox.append(new OutboxRecord(eventId, RewardsEventTypes.TOPIC, "coin_wallet", userId.toString(),
                    EventJsonMapper.INSTANCE.writeValueAsString(envelope)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize CoinsExpired", e);
        }
    }
}
