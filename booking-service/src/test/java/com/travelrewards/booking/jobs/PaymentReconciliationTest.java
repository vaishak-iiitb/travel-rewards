package com.travelrewards.booking.jobs;

import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import com.travelrewards.booking.flights.FareTemplate;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.testsupport.MutableClock;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Report-only payment reconciliation against real Postgres and a scripted (simulated) gateway. */
@Testcontainers
class PaymentReconciliationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final Instant NOW = Instant.parse("2026-06-12T02:15:00Z");
    static JdbcClient jdbc;
    static UUID bucket;

    /** ref -> payment status; refs in {@code down} answer Unavailable. */
    static final class ScriptedGateway implements PaymentClient {
        final Map<String, String> status = new HashMap<>();
        final Set<String> down = new HashSet<>();

        @Override public RemoteResult<Optional<Payment>> findByReference(String ref) {
            if (down.contains(ref)) {
                return new RemoteResult.Unavailable<>("payment circuit open", false);
            }
            String s = status.get(ref);
            return new RemoteResult.Ok<>(s == null ? Optional.empty() : Optional.of(new Payment(UUID.randomUUID(), s, null)));
        }
        @Override public RemoteResult<Payment> authorize(String r, long a, String t, String k) { throw new UnsupportedOperationException(); }
        @Override public RemoteResult<Payment> capture(UUID id, String k) { throw new UnsupportedOperationException(); }
        @Override public RemoteResult<Voided> voidByReference(String r, String k) { throw new UnsupportedOperationException(); }
        @Override public RemoteResult<Payment> refund(UUID id, String k) { throw new UnsupportedOperationException(); }
    }

    @BeforeAll
    static void setUp() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DataSource ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = JdbcClient.create(ds);
        new FlightSeeder(jdbc, ds, new MutableClock(NOW), ZoneId.of("Asia/Kolkata"), FareTemplate.DEFAULT).seed(LocalDate.of(2026, 6, 12), 2);
        bucket = jdbc.sql("SELECT id FROM fare_buckets ORDER BY id LIMIT 1").query(UUID.class).single();
    }

    static UUID booking(String status, long cashPaise, Instant endedAt) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO bookings (id, user_id, status, fare_bucket_id, passenger_count, total_paise, coins_used,
                                      cash_paise, idempotency_key, created_at, updated_at)
                VALUES (:id, :user, :status, :bucket, 1, :total, :coins, :cash, :key, :at, :at)""")
                .param("id", id).param("user", UUID.randomUUID()).param("status", status).param("bucket", bucket)
                .param("total", cashPaise + 100).param("coins", 1).param("cash", cashPaise)
                .param("key", UUID.randomUUID().toString()).param("at", Timestamp.from(endedAt)).update();
        return id;
    }

    @Test
    void reportsEveryDisagreementAndOnlyThose() {
        ScriptedGateway gw = new ScriptedGateway();
        Instant t = NOW.minus(Duration.ofHours(3));
        UUID okConfirmed = booking("CONFIRMED", 10_000, t);
        gw.status.put(okConfirmed.toString(), "CAPTURED");
        UUID confirmedOnlyAuthorized = booking("CONFIRMED", 10_000, t);
        gw.status.put(confirmedOnlyAuthorized.toString(), "AUTHORIZED");
        UUID confirmedNoPayment = booking("CONFIRMED", 10_000, t);
        UUID failedOrphanAuth = booking("FAILED", 10_000, t);
        gw.status.put(failedOrphanAuth.toString(), "AUTHORIZED");
        UUID failedCaptured = booking("FAILED", 10_000, t);
        gw.status.put(failedCaptured.toString(), "CAPTURED");
        for (String fine : new String[] {"VOIDED", "DECLINED", "REFUNDED"}) {
            gw.status.put(booking("FAILED", 10_000, t).toString(), fine);
        }
        booking("FAILED", 10_000, t); // never authorized at all: fine
        booking("CONFIRMED", 0, t);   // coins only: no payment expected, not checked
        UUID unreachable = booking("CONFIRMED", 10_000, t);
        gw.down.add(unreachable.toString());
        gw.status.put(booking("CANCELLED", 10_000, t).toString(), "REFUNDED"); // S27: fine
        UUID cancelledStillCaptured = booking("CANCELLED", 10_000, t);
        gw.status.put(cancelledStillCaptured.toString(), "CAPTURED");
        gw.status.put(booking("CANCELLING", 10_000, t).toString(), "CAPTURED"); // still refunding: not checked

        PaymentReconciliation.Report r = new PaymentReconciliation(jdbc, gw, new MutableClock(NOW), 10_000)
                .run(Duration.ofHours(25), Duration.ofMinutes(5));

        assertThat(r.mismatches()).extracting(PaymentReconciliation.Mismatch::bookingId)
                .containsExactlyInAnyOrder(confirmedOnlyAuthorized, confirmedNoPayment, failedOrphanAuth, failedCaptured,
                        cancelledStillCaptured);
        assertThat(r.mismatches()).filteredOn(m -> m.bookingId().equals(confirmedNoPayment))
                .extracting(PaymentReconciliation.Mismatch::paymentStatus).containsExactly("NONE");
        assertThat(r.checked()).isEqualTo(11);
        assertThat(r.unchecked()).isEqualTo(1);
    }

    @Test
    void onlyBookingsThatEndedInsideTheWindowAreLookedAt() {
        ScriptedGateway gw = new ScriptedGateway();
        Instant base = NOW.plus(Duration.ofDays(10)); // clear of the other test's bookings
        booking("FAILED", 10_000, base.minus(Duration.ofHours(26)));    // too old
        booking("FAILED", 10_000, base.minus(Duration.ofMinutes(2)));   // too fresh: may still be settling
        UUID inside = booking("FAILED", 10_000, base.minus(Duration.ofHours(1)));
        gw.status.put(inside.toString(), "AUTHORIZED");
        booking("PENDING", 10_000, base.minus(Duration.ofHours(1)));    // still running

        PaymentReconciliation.Report r = new PaymentReconciliation(jdbc, gw, new MutableClock(base), 10_000)
                .run(Duration.ofHours(25), Duration.ofMinutes(5));

        assertThat(r.checked()).isEqualTo(1);
        assertThat(r.mismatches()).extracting(PaymentReconciliation.Mismatch::bookingId).containsExactly(inside);
    }
}
