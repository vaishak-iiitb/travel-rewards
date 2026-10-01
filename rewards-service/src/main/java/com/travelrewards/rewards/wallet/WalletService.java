package com.travelrewards.rewards.wallet;

import com.travelrewards.commons.id.Ids;
import com.travelrewards.rewards.ledger.AccountType;
import com.travelrewards.rewards.ledger.Entry;
import com.travelrewards.rewards.ledger.Journal;
import com.travelrewards.rewards.ledger.LedgerAccount;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Credits coins into a new {@link CoinLot} and the cached {@link Wallet}
 * balance, atomically with the ledger posting (ADR-06, ADR-08).
 *
 * <p>Transaction management here uses Spring's {@link TransactionTemplate}
 * over a {@link DataSourceTransactionManager} - programmatic, not the
 * {@code @Transactional} annotation. This class is constructed directly
 * (no Spring {@code ApplicationContext}) in both production wiring and in
 * tests, matching every other class built so far (S3, S4); {@code
 * @Transactional} only works through a Spring AOP proxy, which a plain
 * {@code new WalletService(...)} never gets. Programmatic transactions give
 * the same atomicity guarantee with no proxy requirement.
 *
 * <p>Ordering inside the transaction matters for deadlock avoidance
 * (ADR-08): the wallet row lock is always acquired after the ledger account
 * lookups (which don't lock rows they didn't just insert) and before the lot
 * insert - a single, consistent lock order across every wallet operation
 * this project will add (S6's reserve/commit/release follow the same order).
 */
public class WalletService {

    public static final String EXPENSE_ACCOUNT_CODE = "SYS:REWARDS_EXPENSE";

    private final WalletRepository walletRepository;
    private final CoinLotRepository coinLotRepository;
    private final LedgerService ledgerService;
    private final LedgerAccountRepository ledgerAccountRepository;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public WalletService(
            WalletRepository walletRepository,
            CoinLotRepository coinLotRepository,
            LedgerService ledgerService,
            LedgerAccountRepository ledgerAccountRepository,
            Clock clock,
            DataSource dataSource) {
        this.walletRepository = walletRepository;
        this.coinLotRepository = coinLotRepository;
        this.ledgerService = ledgerService;
        this.ledgerAccountRepository = ledgerAccountRepository;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * Credits {@code coins} to {@code userId}, in a new lot expiring at
     * {@code expiresAt}, posting an EARN journal keyed by
     * {@code (sourceType, sourceId)}. Safe to call more than once with the
     * same {@code (sourceType, sourceId)}: the ledger post is idempotent
     * (S4), and if a lot already exists for the resulting journal id, this
     * call is a no-op beyond that - the wallet is never double-credited.
     *
     * @return the id of the new (or, on a duplicate call, the pre-existing) coin lot's source journal
     */
    public UUID credit(UUID userId, long coins, Instant expiresAt, String sourceType, String sourceId) {
        if (coins <= 0) {
            throw new IllegalArgumentException("coins to credit must be > 0, got: " + coins);
        }

        return transactionTemplate.execute(status -> {
            LedgerAccount userAccount = ledgerAccountRepository.userCoinsAccount(userId);
            LedgerAccount expenseAccount = ledgerAccountRepository.systemAccount(EXPENSE_ACCOUNT_CODE, AccountType.EXPENSE);

            UUID journalId = ledgerService.post(new Journal(sourceType, sourceId, List.of(
                    Entry.debit(expenseAccount.id(), coins),
                    Entry.credit(userAccount.id(), coins))));

            if (coinLotRepository.existsBySourceJournalId(journalId)) {
                return journalId; // already applied by an earlier call - idempotent no-op from here on
            }

            walletRepository.lockForUpdate(userId);

            CoinLot lot = new CoinLot(Ids.newId(clock), userId, coins, coins, clock.instant(), expiresAt, journalId);
            coinLotRepository.insert(lot);
            walletRepository.incrementAvailable(userId, coins);

            return journalId;
        });
    }

    public Wallet walletOf(UUID userId) {
        return walletRepository.find(userId);
    }
}
