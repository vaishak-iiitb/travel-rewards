package com.travelrewards.e2e.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The six invariants (HANDOFF 3.2), checked against what the three services actually stored, after
 * every scenario. Each check is a query whose result must be empty or zero; a violation names the
 * offending rows. Cross-service checks (no orphan hold, reservation or authorization) join the three
 * databases in memory by booking id = booking_ref = merchant_ref.
 */
public final class Invariants {

    private final Stack stack;

    public Invariants(Stack stack) {
        this.stack = stack;
    }

    /** Waits for every saga to end (quiescence), then checks everything and appends the result to the report. */
    public void assertAll(String scenario, Duration quiesce) {
        Instant start = Instant.now();
        Wait.until("all sagas terminal", quiesce, () -> stack.bookingDb.scalar(
                "SELECT COUNT(*) FROM saga_instances WHERE state NOT IN ('CONFIRMED','COMPENSATED','CANCELLED')") == 0);
        List<String> violations = new ArrayList<>();

        // 1. Inventory: seats_available >= 0 and available + active holds + confirmed = total, per fare bucket.
        stack.bookingDb.rows("""
                SELECT fb.id, fb.seats_total, fb.seats_available,
                       COALESCE(SUM(h.quantity) FILTER (WHERE h.status IN ('ACTIVE','CONFIRMED')), 0) AS held
                FROM fare_buckets fb LEFT JOIN holds h ON h.fare_bucket_id = fb.id
                GROUP BY fb.id HAVING fb.seats_available < 0
                    OR fb.seats_available + COALESCE(SUM(h.quantity) FILTER (WHERE h.status IN ('ACTIVE','CONFIRMED')), 0) <> fb.seats_total""")
                .forEach(r -> violations.add("1 inventory: " + r));

        // 2. Ledger: every journal balances.
        stack.rewardsDb.rows("""
                SELECT journal_id FROM ledger_entries GROUP BY journal_id
                HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount ELSE 0 END) <> SUM(CASE direction WHEN 'CREDIT' THEN amount ELSE 0 END)""")
                .forEach(r -> violations.add("2 ledger unbalanced: " + r));

        // 3. Wallet: available = sum(lots.remaining); reserved = sum(RESERVED reservations); available + reserved = ledger balance.
        stack.rewardsDb.rows("""
                SELECT w.user_id, w.available, w.reserved, COALESCE(l.s, 0) AS lots, COALESCE(r.s, 0) AS reservations, COALESCE(b.bal, 0) AS ledger
                FROM coin_wallets w
                LEFT JOIN (SELECT user_id, SUM(remaining) s FROM coin_lots GROUP BY user_id) l ON l.user_id = w.user_id
                LEFT JOIN (SELECT user_id, SUM(amount) s FROM coin_reservations WHERE status = 'RESERVED' GROUP BY user_id) r ON r.user_id = w.user_id
                LEFT JOIN (SELECT a.user_id, SUM(CASE e.direction WHEN 'CREDIT' THEN e.amount ELSE -e.amount END) bal
                           FROM ledger_entries e JOIN ledger_accounts a ON a.id = e.account_id
                           WHERE a.user_id IS NOT NULL AND a.type = 'LIABILITY' GROUP BY a.user_id) b ON b.user_id = w.user_id
                WHERE w.available <> COALESCE(l.s, 0) OR w.reserved <> COALESCE(r.s, 0) OR w.available + w.reserved <> COALESCE(b.bal, 0)
                   OR w.available < 0 OR w.reserved < 0""")
                .forEach(r -> violations.add("3 wallet: " + r));

        // 4 + 5. Per booking, across services: one effect each, and the outcome matches every service's state.
        Map<String, Map<String, Object>> reservations = byKey(stack.rewardsDb.rows(
                "SELECT booking_ref, status, amount, COUNT(*) OVER (PARTITION BY booking_ref) AS n FROM coin_reservations WHERE booking_ref IS NOT NULL"), "booking_ref");
        Map<String, Map<String, Object>> payments = byKey(stack.paymentDb.rows(
                "SELECT merchant_ref, status, amount_paise, COUNT(*) OVER (PARTITION BY merchant_ref) AS n FROM payments"), "merchant_ref");
        int confirmed = 0;
        int failed = 0;
        for (Map<String, Object> b : stack.bookingDb.rows("""
                SELECT b.id::text AS id, b.status, b.pnr, b.coins_used, b.cash_paise, b.passenger_count, b.failure_reason,
                       (SELECT string_agg(h.status, ',') FROM holds h WHERE h.booking_id = b.id) AS holds,
                       (SELECT COUNT(*) FROM tickets t WHERE t.booking_id = b.id) AS tickets,
                       (SELECT COUNT(*) FROM outbox o WHERE o.aggregate_id = b.id::text) AS events
                FROM bookings b""")) {
            String id = (String) b.get("id");
            Map<String, Object> res = reservations.get(id);
            Map<String, Object> pay = payments.get(id);
            long coins = ((Number) b.get("coins_used")).longValue();
            long cash = ((Number) b.get("cash_paise")).longValue();
            String holds = (String) b.get("holds");
            if (res != null && ((Number) res.get("n")).intValue() > 1) {
                violations.add("4 two reservations for booking " + id);
            }
            if (pay != null && ((Number) pay.get("n")).intValue() > 1) {
                violations.add("4 two payments for booking " + id);
            }
            int wantEvents = "CANCELLED".equals(b.get("status")) ? 2 : 1; // S27: confirmed, then cancelled
            if (((Number) b.get("events")).intValue() != wantEvents) {
                violations.add("4 booking " + id + " has " + b.get("events") + " outcome events (want " + wantEvents + ")");
            }
            switch ((String) b.get("status")) {
                case "CONFIRMED" -> {
                    confirmed++;
                    if (!"CONFIRMED".equals(holds)) violations.add("5 confirmed " + id + " but hold " + holds);
                    if (b.get("pnr") == null) violations.add("5 confirmed " + id + " without PNR");
                    if (((Number) b.get("tickets")).intValue() != ((Number) b.get("passenger_count")).intValue())
                        violations.add("5 confirmed " + id + " with " + b.get("tickets") + " tickets");
                    if (coins > 0 && (res == null || !"COMMITTED".equals(res.get("status")) || ((Number) res.get("amount")).longValue() != coins))
                        violations.add("5 confirmed " + id + " but coins " + res);
                    if (cash > 0 && (pay == null || !"CAPTURED".equals(pay.get("status")) || ((Number) pay.get("amount_paise")).longValue() != cash))
                        violations.add("5 confirmed " + id + " but payment " + pay);
                }
                case "FAILED" -> {
                    failed++;
                    if (holds != null && (holds.contains("ACTIVE") || holds.contains("CONFIRMED")))
                        violations.add("5 orphan hold: failed " + id + " hold " + holds);
                    if (res != null && ("RESERVED".equals(res.get("status")) || "COMMITTED".equals(res.get("status"))))
                        violations.add("5 orphan reservation: failed " + id + " coins " + res.get("status"));
                    if (pay != null && ("AUTHORIZED".equals(pay.get("status")) || "CAPTURED".equals(pay.get("status"))))
                        violations.add("5 orphan authorization: failed " + id + " payment " + pay.get("status"));
                    if (((Number) b.get("tickets")).intValue() != 0) violations.add("5 failed " + id + " has tickets");
                }
                case "CANCELLED" -> { // S27: everything given back, once
                    if (!"CANCELLED".equals(holds)) violations.add("5 cancelled " + id + " but hold " + holds);
                    if (coins > 0 && (res == null || !"REFUNDED".equals(res.get("status")) || ((Number) res.get("amount")).longValue() != coins))
                        violations.add("5 cancelled " + id + " but coins " + res);
                    if (cash > 0 && (pay == null || !"REFUNDED".equals(pay.get("status")) || ((Number) pay.get("amount_paise")).longValue() != cash))
                        violations.add("5 cancelled " + id + " but payment " + pay);
                }
                default -> violations.add("5 booking " + id + " still " + b.get("status"));
            }
        }
        // Remote state with no booking behind it at all (a request that arrived after everything ended).
        Map<String, Boolean> known = new HashMap<>();
        stack.bookingDb.rows("SELECT id::text AS id FROM bookings").forEach(r -> known.put((String) r.get("id"), true));
        reservations.forEach((ref, r) -> {
            if (!known.containsKey(ref) && ("RESERVED".equals(r.get("status")) || "COMMITTED".equals(r.get("status"))))
                violations.add("5 reservation for unknown booking " + ref);
        });
        payments.forEach((ref, p) -> {
            if (!known.containsKey(ref) && ("AUTHORIZED".equals(p.get("status")) || "CAPTURED".equals(p.get("status"))))
                violations.add("5 payment for unknown booking " + ref);
        });

        // 6. Money: every money column is an integer count of minor units (bigint).
        for (Db db : List.of(stack.rewardsDb, stack.bookingDb, stack.paymentDb)) {
            db.rows("""
                    SELECT table_name, column_name, data_type FROM information_schema.columns
                    WHERE table_schema = 'public' AND data_type <> 'bigint'
                      AND (column_name LIKE '%paise%' OR column_name IN ('amount', 'coins_used', 'available', 'reserved', 'remaining', 'coins'))""")
                    .forEach(r -> violations.add("6 money column not bigint: " + r));
        }

        report(scenario, confirmed, failed, violations, Duration.between(start, Instant.now()));
        if (!violations.isEmpty()) {
            throw new AssertionError("invariants violated after " + scenario + ":\n  " + String.join("\n  ", violations));
        }
    }

    private static Map<String, Map<String, Object>> byKey(List<Map<String, Object>> rows, String key) {
        Map<String, Map<String, Object>> m = new HashMap<>();
        rows.forEach(r -> m.put(String.valueOf(r.get(key)), r));
        return m;
    }

    private void report(String scenario, int confirmed, int failed, List<String> violations, Duration took) {
        Path file = Path.of(System.getProperty("e2e.reportFile", "target/e2e-report.md"));
        String line = "| " + scenario + " | " + confirmed + " | " + failed + " | "
                + (violations.isEmpty() ? "all 6 hold" : violations.size() + " VIOLATIONS") + " |\n";
        try {
            if (!Files.exists(file)) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, "# E2E run " + Instant.now() + "\n\nCumulative booking counts after each scenario.\n\n"
                        + "| Scenario | Confirmed (total) | Failed (total) | Invariants |\n|---|---|---|---|\n");
            }
            Files.writeString(file, line, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
