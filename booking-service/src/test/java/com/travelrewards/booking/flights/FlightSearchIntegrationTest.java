package com.travelrewards.booking.flights;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.testsupport.MutableClock;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Search over HTTP with real Postgres and Redis. The clock sits on Saturday 2026-06-13 06:00 IST. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "booking.seed.enabled=false", "booking.search.cache-ttl=60s", "booking.search.cache-ttl-jitter=0s"})
@Testcontainers
class FlightSearchIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static final Instant NOW = Instant.parse("2026-06-13T00:30:00Z"); // Sat 06:00 IST
    static final MutableClock CLOCK = new MutableClock(NOW);
    static final String MONDAY = "2026-06-15";
    static final String SATURDAY = "2026-06-13";

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }
    }

    @Autowired TestRestTemplate http;
    @Autowired FlightSeeder seeder;
    @Autowired JdbcClient jdbc;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired MeterRegistry meters;
    final ObjectMapper json = new ObjectMapper();

    static boolean seeded;

    @BeforeEach
    void seedOnceAndFlushCache() {
        CLOCK.set(NOW);
        if (!seeded) {
            seeder.seed(LocalDate.of(2026, 6, 13), 30);
            seeded = true;
        }
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    @Test
    void returnsTheDaysFlightsWithFaresCheapestFirst() throws Exception {
        JsonNode r = search("origin=DEL&destination=BOM&date=" + MONDAY + "&passengers=2&sort=departure");
        assertThat(flightNos(r)).containsExactly("TR101", "TR103", "TR105");
        assertThat(r.get("total_results").asInt()).isEqualTo(3);
        JsonNode first = r.get("items").get(0);
        assertThat(first.get("departure_at").asText()).isEqualTo("2026-06-15T00:30:00Z");
        assertThat(first.get("duration_min").asLong()).isEqualTo(130);
        assertThat(first.get("cabin").asText()).isEqualTo("ECONOMY");
        JsonNode fares = first.get("fares");
        assertThat(fares).hasSize(3);
        assertThat(fares.get(0).get("fare_class").asText()).isEqualTo("Q");
        assertThat(fares.get(0).get("price_paise").asLong()).isEqualTo(455_000);
        assertThat(fares.get(0).get("total_paise").asLong()).isEqualTo(910_000);
        assertThat(first.get("lowest_price_paise").asLong()).isEqualTo(455_000);
    }

    @Test
    void weekdayOnlyAndWeekendOnlySchedulesAppearOnTheirDays() throws Exception {
        assertThat(flightNos(search("origin=DEL&destination=BOM&date=2026-06-14&sort=departure")))
                .containsExactly("TR101", "TR103"); // Sunday: no TR105
        assertThat(flightNos(search("origin=DEL&destination=GOI&date=2026-06-14"))).containsExactly("TR501");
        assertThat(flightNos(search("origin=DEL&destination=GOI&date=" + MONDAY))).isEmpty();
    }

    @Test
    void cabinAndPassengerCountFilterTheFares() throws Exception {
        JsonNode business = search("origin=BOM&destination=BLR&date=" + MONDAY + "&cabin=business");
        assertThat(business.get("items").get(0).get("fares")).hasSize(1);
        assertThat(business.get("items").get(0).get("fares").get(0).get("fare_class").asText()).isEqualTo("J");

        jdbc.sql("""
                UPDATE fare_buckets SET seats_available = 1 WHERE cabin = 'BUSINESS' AND flight_instance_id =
                  (SELECT id FROM flight_instances WHERE flight_no = 'TR302' AND departure_at::date = '2026-06-15')""").update();
        assertThat(flightNos(search("origin=BLR&destination=BOM&date=" + MONDAY + "&cabin=BUSINESS&passengers=2")))
                .as("one seat left cannot seat two").isEmpty();
        assertThat(flightNos(search("origin=BLR&destination=BOM&date=" + MONDAY + "&cabin=BUSINESS&passengers=1")))
                .containsExactly("TR302");
    }

    @Test
    void flightsThatAlreadyDepartedAreNotOffered() throws Exception {
        CLOCK.set(Instant.parse("2026-06-13T03:00:00Z")); // Sat 08:30 IST: TR101 (06:00) has left
        assertThat(flightNos(search("origin=DEL&destination=BOM&date=" + SATURDAY + "&sort=departure")))
                .containsExactly("TR103");
    }

    @Test
    void sortingAndPaging() throws Exception {
        JsonNode byDuration = search("origin=DEL&destination=BOM&date=" + MONDAY + "&sort=duration");
        assertThat(byDuration.get("items").get(2).get("flight_no").asText()).as("135 min is longest").isEqualTo("TR103");
        JsonNode page = search("origin=DEL&destination=BOM&date=" + MONDAY + "&sort=departure&size=1&page=1");
        assertThat(flightNos(page)).containsExactly("TR103");
        assertThat(page.get("total_results").asInt()).isEqualTo(3);
    }

    /**
     * Cache-aside, and the consistency stance: within the TTL a search can show seats that are
     * already gone; the hold (S16) is the authority. After expiry or eviction it is fresh again.
     */
    @Test
    void theSecondSearchIsACacheHitAndMayBeStaleUntilTheTtl() throws Exception {
        String q = "origin=HYD&destination=CCU&date=" + MONDAY + "&cabin=PREMIUM_ECONOMY";
        double hits = counter("hit");
        double misses = counter("miss");
        assertThat(seats(search(q))).isEqualTo(18);
        assertThat(counter("miss")).isEqualTo(misses + 1);

        jdbc.sql("""
                UPDATE fare_buckets SET seats_available = 5 WHERE cabin = 'PREMIUM_ECONOMY' AND flight_instance_id =
                  (SELECT id FROM flight_instances WHERE flight_no = 'TR601' AND departure_at::date = '2026-06-15')""").update();
        assertThat(seats(search(q))).as("cached: stale on purpose").isEqualTo(18);
        assertThat(counter("hit")).isEqualTo(hits + 1);
        assertThat(redisTemplate.getExpire("search:v1:HYD:CCU:2026-06-15:PREMIUM_ECONOMY")).isBetween(1L, 60L);

        redisTemplate.delete("search:v1:HYD:CCU:2026-06-15:PREMIUM_ECONOMY"); // what TTL expiry does
        assertThat(seats(search(q))).isEqualTo(5);
    }

    @Test
    void oneCachedEntryServesEveryPassengerCount() throws Exception {
        double misses = counter("miss");
        search("origin=MAA&destination=BLR&date=" + MONDAY + "&passengers=1");
        search("origin=MAA&destination=BLR&date=" + MONDAY + "&passengers=4");
        assertThat(counter("miss")).isEqualTo(misses + 1);
    }

    @Test
    void badQueriesAre422() {
        assertCode("origin=DEL&destination=DEL&date=" + MONDAY, "SAME_ORIGIN_AND_DESTINATION");
        assertCode("origin=DEL&destination=BOM&date=" + MONDAY + "&cabin=FIRST", "INVALID_CABIN");
        assertCode("origin=DEL&destination=BOM&date=2026-06-12", "DATE_OUT_OF_RANGE");
        assertCode("origin=DEL&destination=BOM&date=" + MONDAY + "&passengers=10", "VALIDATION_FAILED");
        assertCode("origin=del&destination=BOM&date=" + MONDAY, "VALIDATION_FAILED");
        assertCode("origin=DEL&destination=BOM&date=" + MONDAY + "&sort=cheapest", "INVALID_SORT");
    }

    // ------------------------------------------------------------------ helpers

    JsonNode search(String query) throws Exception {
        ResponseEntity<String> r = http.getForEntity("/api/flights/search?" + query, String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return json.readTree(r.getBody());
    }

    void assertCode(String query, String code) {
        ResponseEntity<String> r = http.getForEntity("/api/flights/search?" + query, String.class);
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(422);
        assertThat(r.getBody()).contains("\"error_code\":\"" + code + "\"");
    }

    static List<String> flightNos(JsonNode results) {
        List<String> out = new ArrayList<>();
        results.get("items").forEach(i -> out.add(i.get("flight_no").asText()));
        return out;
    }

    static int seats(JsonNode results) {
        return results.get("items").get(0).get("fares").get(0).get("seats_available").asInt();
    }

    double counter(String result) {
        return meters.counter("booking.search.cache", "result", result).count();
    }

    @BeforeAll
    static void requireSaturday() {
        assertThat(LocalDate.parse(SATURDAY).getDayOfWeek()).isEqualTo(java.time.DayOfWeek.SATURDAY);
    }
}
