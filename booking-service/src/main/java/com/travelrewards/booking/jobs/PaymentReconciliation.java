package com.travelrewards.booking.jobs;

import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Report-only payment reconciliation (after S35): for every booking with a cash part that ended in
 * the window, asks the (simulated) gateway what it holds under merchant_ref = booking id and checks
 * that the two agree:
 * <ul>
 *   <li>CONFIRMED needs a CAPTURED payment;</li>
 *   <li>FAILED needs no live money: no payment, or DECLINED, VOIDED or REFUNDED. An AUTHORIZED or
 *       CAPTURED payment behind a FAILED booking is an orphan (invariant 5).</li>
 *   <li>CANCELLED (S27) needs a REFUNDED payment. A CANCELLING booking is still refunding: skipped.</li>
 * </ul>
 * It never repairs anything: like the rewards reconciliation, an automatic "fix" could pick the wrong
 * side and destroy the evidence. Mismatches are logged and counted; bookings the gateway could not be
 * asked about (outage, breaker open) are counted as unchecked and looked at again on the next run.
 * A real merchant would reconcile against the acquirer's settlement files; this checks live state.
 */
public class PaymentReconciliation {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliation.class);

    public record Mismatch(UUID bookingId, String bookingStatus, String paymentStatus) {}

    public record Report(int checked, int unchecked, List<Mismatch> mismatches) {}

    private final JdbcClient jdbc;
    private final PaymentClient payments;
    private final Clock clock;
    private final int limit;

    public PaymentReconciliation(JdbcClient jdbc, PaymentClient payments, Clock clock, int limit) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.clock = clock;
        this.limit = limit;
    }

    /** Bookings that ended between {@code now - lookback} and {@code now - settle} (settle: let late writes land). */
    public Report run(Duration lookback, Duration settle) {
        Instant now = clock.instant();
        record Ended(UUID id, String status) {}
        List<Ended> ended = jdbc.sql("""
                        SELECT id, status FROM bookings
                        WHERE status IN ('CONFIRMED', 'FAILED', 'CANCELLED') AND cash_paise > 0
                          AND updated_at >= :from AND updated_at < :to
                        ORDER BY updated_at, id LIMIT :limit""")
                .param("from", Timestamp.from(now.minus(lookback)))
                .param("to", Timestamp.from(now.minus(settle)))
                .param("limit", limit)
                .query((rs, n) -> new Ended(rs.getObject("id", UUID.class), rs.getString("status")))
                .list();
        int checked = 0;
        int unchecked = 0;
        List<Mismatch> mismatches = new ArrayList<>();
        for (Ended b : ended) {
            RemoteResult<Optional<PaymentClient.Payment>> r = payments.findByReference(b.id().toString());
            if (!(r instanceof RemoteResult.Ok<Optional<PaymentClient.Payment>> ok)) {
                unchecked++;
                continue;
            }
            checked++;
            String payment = ok.value().map(PaymentClient.Payment::status).orElse("NONE");
            if (!agrees(b.status(), payment)) {
                mismatches.add(new Mismatch(b.id(), b.status(), payment));
                log.warn("payment reconciliation: booking {} is {} but its payment is {}", b.id(), b.status(), payment);
            }
        }
        if (ended.size() == limit) {
            log.warn("payment reconciliation hit its limit of {} bookings; the rest of the window was not checked", limit);
        }
        return new Report(checked, unchecked, List.copyOf(mismatches));
    }

    static boolean agrees(String bookingStatus, String paymentStatus) {
        return switch (bookingStatus) {
            case "CONFIRMED" -> "CAPTURED".equals(paymentStatus);
            case "CANCELLED" -> "REFUNDED".equals(paymentStatus);
            case "FAILED" -> switch (paymentStatus) {
                case "NONE", "DECLINED", "VOIDED", "REFUNDED" -> true;
                default -> false;
            };
            default -> true;
        };
    }
}
