package com.travelrewards.rewards.jobs;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Nightly reconciliation (invariants 2 and 3). It never repairs anything:
 * it reports, logs at ERROR and drives the {@code rewards.reconciliation.mismatches}
 * gauge so an alert fires. A human decides the fix (see the runbook).
 *
 * <p>Checks, each over every user:
 * <ul>
 *   <li><b>ledger</b>: wallet.available + wallet.reserved = balance of USER:x:COINS (credits - debits)</li>
 *   <li><b>lots</b>: wallet.available = sum(lot.remaining). This counts every lot, including expired
 *       ones the expiry job has not reached yet, because the wallet still counts those coins until
 *       the job runs. Those coins are reported separately as {@code expiredUnswept}.</li>
 *   <li><b>reservations</b>: wallet.reserved = sum(amount) of RESERVED reservations</li>
 *   <li><b>journals</b>: every journal balances (sum debits = sum credits)</li>
 * </ul>
 * Each query reads one consistent snapshot (one statement). Full scans are fine at demo scale.
 * At production scale this would run per user range, against a replica.
 */
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    public record Report(List<UUID> ledgerMismatches, List<UUID> lotMismatches, List<UUID> reservationMismatches,
                         int unbalancedJournals, long expiredUnswept) {
        public int mismatches() {
            return ledgerMismatches.size() + lotMismatches.size() + reservationMismatches.size() + unbalancedJournals;
        }
    }

    private final JdbcClient jdbc;
    private final Clock clock;

    public ReconciliationService(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Report run() {
        List<UUID> ledger = users("""
                SELECT w.user_id FROM coin_wallets w
                LEFT JOIN (
                    SELECT a.user_id, SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END) AS bal
                    FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id
                    WHERE a.user_id IS NOT NULL AND a.type = 'LIABILITY'
                    GROUP BY a.user_id
                ) l ON l.user_id = w.user_id
                WHERE w.available + w.reserved <> COALESCE(l.bal, 0)
                """);
        List<UUID> lots = users("""
                SELECT w.user_id FROM coin_wallets w
                LEFT JOIN (SELECT user_id, SUM(remaining) AS s FROM coin_lots GROUP BY user_id) l ON l.user_id = w.user_id
                WHERE w.available <> COALESCE(l.s, 0)
                """);
        List<UUID> reservations = users("""
                SELECT w.user_id FROM coin_wallets w
                LEFT JOIN (SELECT user_id, SUM(amount) AS s FROM coin_reservations WHERE status = 'RESERVED' GROUP BY user_id) r
                  ON r.user_id = w.user_id
                WHERE w.reserved <> COALESCE(r.s, 0)
                """);
        int unbalanced = jdbc.sql("""
                SELECT COUNT(*)::int FROM (
                    SELECT journal_id FROM ledger_entries GROUP BY journal_id
                    HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount ELSE 0 END)
                        <> SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE 0 END)
                ) x
                """).query(Integer.class).single();
        long expiredUnswept = jdbc.sql("SELECT COALESCE(SUM(remaining), 0) FROM coin_lots WHERE remaining > 0 AND expires_at <= :now")
                .param("now", Timestamp.from(clock.instant())).query(Long.class).single();

        Report report = new Report(ledger, lots, reservations, unbalanced, expiredUnswept);
        if (report.mismatches() > 0) {
            log.error("RECONCILIATION MISMATCH: ledger={} lots={} reservations={} unbalancedJournals={} (sample users: {})",
                    ledger.size(), lots.size(), reservations.size(), unbalanced,
                    sample(ledger, lots, reservations));
        } else {
            log.info("Reconciliation clean (expired-but-unswept coins: {})", expiredUnswept);
        }
        return report;
    }

    private List<UUID> users(String sql) {
        return jdbc.sql(sql).query((rs, n) -> (UUID) rs.getObject(1)).list();
    }

    @SafeVarargs
    private static List<UUID> sample(List<UUID>... lists) {
        return java.util.Arrays.stream(lists).flatMap(List::stream).distinct().limit(10).toList();
    }
}
