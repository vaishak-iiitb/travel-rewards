package com.travelrewards.rewards.ledger;

import com.travelrewards.commons.id.Ids;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Posts {@link Journal}s to the append-only ledger (ADR-06). Two guarantees:
 *
 * <ul>
 *   <li><b>Balanced</b>: {@link Journal#assertBalanced()} runs before any SQL,
 *       so an unbalanced journal never reaches the database.</li>
 *   <li><b>Idempotent</b>: {@code post} is safe to call twice with a journal
 *       that has the same {@code (sourceType, sourceId)} - the second call
 *       detects the existing journal via the {@code UNIQUE(source_type,
 *       source_id)} constraint and returns its id without inserting entries
 *       again. This is what makes redelivered Kafka messages (S10) and
 *       retried saga steps (S19-22) safe to re-post.</li>
 * </ul>
 *
 * <p>Callers are expected to run {@code post} inside their own
 * {@code @Transactional} boundary alongside any other writes for the same
 * business operation (e.g. updating a {@code coin_wallets} row) - this class
 * does not open or manage transactions itself, matching
 * {@code OutboxRepository}'s stance in platform-commons.
 */
public class LedgerService {

    private final JdbcClient jdbcClient;
    private final Clock clock;

    public LedgerService(JdbcClient jdbcClient, Clock clock) {
        this.jdbcClient = jdbcClient;
        this.clock = clock;
    }

    public UUID post(Journal journal) {
        return tryPost(journal).journalId();
    }

    /**
     * Same as {@link #post}, but tells the caller whether THIS call was the
     * one that actually inserted the journal ({@code newlyPosted = true}) or
     * whether it found an already-posted journal and did nothing further
     * ({@code newlyPosted = false}). {@link #post} is kept as the simple
     * entry point for callers that only need the id (S4, S5's
     * {@code WalletService.credit}, which uses a different idempotency
     * check); callers that need to conditionally apply a side effect only on
     * first post - S6's {@code ReservationService.clawback}, which has no
     * natural "does a row exist for this journal" marker the way a coin lot
     * does - use {@code tryPost} directly instead.
     */
    public PostResult tryPost(Journal journal) {
        journal.assertBalanced();

        UUID newJournalId = Ids.newId(clock);
        Optional<UUID> inserted = jdbcClient.sql("""
                INSERT INTO ledger_journals (id, source_type, source_id)
                VALUES (:id, :sourceType, :sourceId)
                ON CONFLICT (source_type, source_id) DO NOTHING
                RETURNING id
                """)
                .param("id", newJournalId)
                .param("sourceType", journal.sourceType())
                .param("sourceId", journal.sourceId())
                .query((rs, rowNum) -> (UUID) rs.getObject("id"))
                .optional();

        if (inserted.isEmpty()) {
            // Already posted by an earlier call (or another instance) - idempotent no-op.
            return new PostResult(existingJournalId(journal.sourceType(), journal.sourceId()), false);
        }

        UUID journalId = inserted.get();
        for (Entry entry : journal.entries()) {
            jdbcClient.sql("""
                    INSERT INTO ledger_entries (journal_id, account_id, direction, amount)
                    VALUES (:journalId, :accountId, :direction, :amount)
                    """)
                    .param("journalId", journalId)
                    .param("accountId", entry.accountId())
                    .param("direction", entry.direction().name())
                    .param("amount", entry.amount())
                    .update();
        }
        return new PostResult(journalId, true);
    }

    /** Result of {@link #tryPost}. {@code newlyPosted} is false exactly when this call was a duplicate of an already-posted journal. */
    public record PostResult(UUID journalId, boolean newlyPosted) {}

    private UUID existingJournalId(String sourceType, String sourceId) {
        return jdbcClient.sql("SELECT id FROM ledger_journals WHERE source_type = :sourceType AND source_id = :sourceId")
                .param("sourceType", sourceType)
                .param("sourceId", sourceId)
                .query((rs, rowNum) -> (UUID) rs.getObject("id"))
                .single();
    }

    /** Raw net (credits - debits) for the account. Sign interpretation is per {@link AccountType} - see its javadoc. */
    public long balanceOf(UUID accountId) {
        Long balance = jdbcClient.sql("""
                SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END), 0)
                FROM ledger_entries
                WHERE account_id = :accountId
                """)
                .param("accountId", accountId)
                .query(Long.class)
                .single();
        return balance == null ? 0L : balance;
    }

    public int entryCountForJournal(UUID journalId) {
        Integer count = jdbcClient.sql("SELECT COUNT(*)::int FROM ledger_entries WHERE journal_id = :journalId")
                .param("journalId", journalId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }
}
