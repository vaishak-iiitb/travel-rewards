package com.travelrewards.booking.flights;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Runs in method order on one database: the first test seeds, later ones rerun and inspect. */
@Testcontainers
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class FlightSeederTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final LocalDate MONDAY = LocalDate.of(2026, 6, 15);
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static JdbcClient jdbc;
    static FlightSeeder seeder;

    @BeforeAll
    static void setUp() {
        Flyway.configure().dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration").load().migrate();
        DataSource ds = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        jdbc = JdbcClient.create(ds);
        seeder = new FlightSeeder(jdbc, ds, Clock.fixed(Instant.parse("2026-06-14T00:00:00Z"), ZoneOffset.UTC), IST,
                FareTemplate.DEFAULT);
    }

    @Test
    @org.junit.jupiter.api.Order(1)
    void seedsEveryOperatingDayOfEverySchedule() {
        FlightSeeder.Result r = seeder.seed(MONDAY, 14);
        // Two full weeks: 9 daily schedules x 14 + 3 weekday-only x 10 + 2 weekend-only x 4.
        assertThat(r.instancesCreated()).isEqualTo(9 * 14 + 3 * 10 + 2 * 4);
        assertThat(r.bucketsCreated()).isEqualTo(r.instancesCreated() * FareTemplate.DEFAULT.size());

        Instant tr101 = jdbc.sql("SELECT departure_at FROM flight_instances WHERE flight_no = 'TR101' ORDER BY departure_at LIMIT 1")
                .query(Instant.class).single();
        assertThat(tr101).as("06:00 IST").isEqualTo(Instant.parse("2026-06-15T00:30:00Z"));
        assertThat(count("SELECT COUNT(*)::int FROM flight_instances WHERE flight_no = 'TR501'")).isEqualTo(4);
        long qPrice = jdbc.sql("""
                SELECT fb.price_paise FROM fare_buckets fb JOIN flight_instances fi ON fi.id = fb.flight_instance_id
                WHERE fi.flight_no = 'TR101' AND fb.fare_class = 'Q' LIMIT 1""").query(Long.class).single();
        assertThat(qPrice).isEqualTo(455_000L); // 130 min x Rs 35 = Rs 4,550
    }

    @Test
    @org.junit.jupiter.api.Order(2)
    void aRerunCreatesNothingAndChangesNothing() {
        List<String> before = snapshot();
        // A bucket with seats already held must keep its count: a reseed must never reset inventory.
        jdbc.sql("UPDATE fare_buckets SET seats_available = seats_available - 7 WHERE id = (SELECT id FROM fare_buckets ORDER BY id LIMIT 1)")
                .update();
        List<String> afterHold = snapshot();

        FlightSeeder.Result again = seeder.seed(MONDAY, 14);
        assertThat(again).isEqualTo(new FlightSeeder.Result(0, 0));
        assertThat(snapshot()).isEqualTo(afterHold).isNotEqualTo(before);
    }

    @Test
    @org.junit.jupiter.api.Order(3)
    void extendingTheWindowAddsOnlyTheNewDays() {
        FlightSeeder.Result r = seeder.seed(MONDAY, 21);
        assertThat(r.instancesCreated()).isEqualTo(9 * 7 + 3 * 5 + 2 * 2);
    }

    /** The search query must use idx_flights_search (equality on origin/destination, range on departure_at). */
    @Test
    @org.junit.jupiter.api.Order(4)
    void searchUsesTheCompositeIndex() {
        seeder.seed(MONDAY, 90);
        jdbc.sql("ANALYZE flight_instances").update();
        jdbc.sql("ANALYZE fare_buckets").update();
        String sql = FlightSearchRepository.SQL
                .replace(":cabin", "'ECONOMY'").replace(":origin", "'DEL'").replace(":destination", "'BOM'")
                .replace(":from", "'2026-06-20T00:00:00+05:30'").replace(":to", "'2026-06-21T00:00:00+05:30'");
        String plan = String.join("\n", jdbc.sql("EXPLAIN " + sql).query(String.class).list());
        assertThat(plan).as(plan).contains("idx_flights_search");
        assertThat(plan).as(plan).doesNotContain("Seq Scan on flight_instances");
    }

    private static int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }

    private static List<String> snapshot() {
        return jdbc.sql("""
                SELECT fi.id || '|' || fi.departure_at || '|' || fb.id || '|' || fb.fare_class || '|' || fb.price_paise
                       || '|' || fb.seats_available
                FROM flight_instances fi JOIN fare_buckets fb ON fb.flight_instance_id = fi.id
                ORDER BY fi.id, fb.fare_class""").query(String.class).list();
    }
}
