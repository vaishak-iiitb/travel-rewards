package com.travelrewards.booking.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.bookings.BookingCancellation;
import com.travelrewards.booking.bookings.BookingEvents;
import com.travelrewards.booking.bookings.BookingRepository;
import com.travelrewards.booking.saga.SagaBackoff;
import com.travelrewards.booking.saga.SagaKickoff;
import com.travelrewards.booking.saga.SagaOrchestrator;
import com.travelrewards.booking.saga.SagaRepository;
import com.travelrewards.booking.saga.SagaRunner;
import com.travelrewards.booking.saga.steps.AuthorizePaymentStep;
import com.travelrewards.booking.saga.steps.CapturePaymentStep;
import com.travelrewards.booking.saga.steps.CommitCoinsStep;
import com.travelrewards.booking.saga.steps.HoldInventoryStep;
import com.travelrewards.booking.saga.steps.IssueTicketStep;
import com.travelrewards.booking.saga.steps.PnrGenerator;
import com.travelrewards.booking.saga.steps.RefundCoinsStep;
import com.travelrewards.booking.saga.steps.RefundPaymentStep;
import com.travelrewards.booking.saga.steps.ReleaseSeatsStep;
import com.travelrewards.booking.saga.steps.ReserveCoinsStep;
import com.travelrewards.commons.outbox.OutboxRepository;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.travelrewards.booking.bookings.BookingService;
import com.travelrewards.booking.auth.ServiceTokenKeys;
import com.travelrewards.booking.flights.SearchCache;
import com.travelrewards.booking.clients.HttpPaymentClient;
import com.travelrewards.booking.clients.HttpRewardsClient;
import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.ResilienceSettings;
import com.travelrewards.booking.clients.ResilientHttp;
import com.travelrewards.booking.clients.RewardsClient;
import com.travelrewards.commons.security.JwtSupport;
import com.travelrewards.commons.security.ServiceTokenIssuer;
import java.util.List;
import com.travelrewards.booking.rewards.HttpRewardsWalletClient;
import com.travelrewards.booking.rewards.RewardsWalletClient;
import com.travelrewards.commons.idempotency.IdempotencyService;
import com.travelrewards.commons.idempotency.IdempotentExecutor;
import com.travelrewards.booking.flights.FareTemplate;
import com.travelrewards.booking.flights.FlightSearchRepository;
import com.travelrewards.booking.flights.FlightSearchService;
import com.travelrewards.booking.flights.FlightSeeder;
import com.travelrewards.booking.inventory.FareBucketRepository;
import com.travelrewards.booking.inventory.HoldRepository;
import com.travelrewards.booking.inventory.HoldService;
import com.travelrewards.booking.inventory.InventoryInvariant;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.random.RandomGenerator;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
public class BookingConfig {

    private static final Logger log = LoggerFactory.getLogger(BookingConfig.class);

    @Bean
    ZoneId bookingZone(@Value("${booking.seed.zone:Asia/Kolkata}") String zone) {
        return ZoneId.of(zone);
    }

    @Bean
    FlightSeeder flightSeeder(JdbcClient jdbc, DataSource dataSource, Clock clock, ZoneId bookingZone) {
        return new FlightSeeder(jdbc, dataSource, clock, bookingZone, FareTemplate.DEFAULT);
    }

    @Bean
    FlightSearchRepository flightSearchRepository(JdbcClient jdbc) {
        return new FlightSearchRepository(jdbc);
    }

    @Bean
    SearchCache searchCache(StringRedisTemplate redis, ObjectMapper mapper, MeterRegistry meters) {
        return new SearchCache(redis, mapper, meters);
    }

    @Bean
    FlightSearchService flightSearchService(FlightSearchRepository repo, SearchCache cache, Clock clock, ZoneId bookingZone,
                                            @Value("${booking.search.cache-ttl:45s}") Duration ttl,
                                            @Value("${booking.search.cache-ttl-jitter:15s}") Duration jitter,
                                            @Value("${booking.search.cache-enabled:true}") boolean cacheEnabled) {
        return new FlightSearchService(repo, cache, clock, bookingZone, ttl, jitter, RandomGenerator.getDefault(), cacheEnabled);
    }

    // S16: inventory
    @Bean FareBucketRepository fareBucketRepository(JdbcClient jdbc) { return new FareBucketRepository(jdbc); }
    @Bean HoldRepository holdRepository(JdbcClient jdbc) { return new HoldRepository(jdbc); }
    @Bean InventoryInvariant inventoryInvariant(JdbcClient jdbc) { return new InventoryInvariant(jdbc); }

    @Bean
    HoldService holdService(HoldRepository holds, FareBucketRepository buckets, Clock clock, DataSource dataSource,
                            @Value("${booking.hold.ttl:10m}") Duration ttl,
                            @Value("${booking.hold.hard-cap:15m}") Duration hardCap) {
        return new HoldService(holds, buckets, clock, ttl, hardCap, dataSource);
    }

    // S18: bookings
    @Bean BookingRepository bookingRepository(JdbcClient jdbc) { return new BookingRepository(jdbc); }
    @Bean BookingService bookingService(BookingRepository repo, ObjectMapper mapper, Clock clock) {
        return new BookingService(repo, mapper, clock);
    }
    @Bean BookingCancellation bookingCancellation(JdbcClient jdbc, SagaRepository sagas, Clock clock, DataSource dataSource) {
        return new BookingCancellation(jdbc, sagas, clock, dataSource);
    }
    @Bean IdempotencyService idempotencyService(JdbcClient jdbc) { return new IdempotencyService(jdbc); }

    /** Nightly purge of old Idempotency-Keys (ADR-20 retention). */
    @Bean
    com.travelrewards.commons.idempotency.IdempotencyKeyCleanup idempotencyKeyCleanup(
            com.travelrewards.commons.idempotency.IdempotencyService service, java.time.Clock clock,
            io.micrometer.core.instrument.MeterRegistry meters,
            @org.springframework.beans.factory.annotation.Value("${idempotency.retention:7d}") java.time.Duration retention) {
        return new com.travelrewards.commons.idempotency.IdempotencyKeyCleanup(service, clock, retention, meters);
    }
    @Bean IdempotentExecutor idempotentExecutor(IdempotencyService service, DataSource dataSource, ObjectMapper mapper) {
        return new IdempotentExecutor(service, dataSource, mapper);
    }

    @Bean
    RewardsWalletClient rewardsWalletClient(@Value("${booking.rewards.base-url:http://localhost:8081}") String baseUrl,
                                            @Value("${booking.rewards.connect-timeout:500ms}") Duration connect,
                                            @Value("${booking.rewards.read-timeout:1500ms}") Duration read,
                                            MeterRegistry meters) {
        return new HttpRewardsWalletClient(baseUrl, connect, read, meters);
    }

    // S20: clients for the saga's remote steps (ADR-16, ADR-23)
    @Bean
    RewardsClient rewardsClient(@Value("${booking.rewards.base-url:http://localhost:8081}") String baseUrl,
                                ServiceTokenKeys keys, Clock clock, ObjectMapper mapper, MeterRegistry meters) {
        ServiceTokenIssuer tokens = new ServiceTokenIssuer(
                JwtSupport.encoder(keys.publicKey(), keys.privateKey(), "booking-service-1"), clock,
                "booking-service", "rewards-service", List.of("rewards:reserve"), Duration.ofMinutes(5));
        return new HttpRewardsClient(new ResilientHttp("rewards", baseUrl, ResilienceSettings.defaults(), mapper, meters), tokens);
    }

    @Bean
    PaymentClient paymentClient(@Value("${booking.payment.base-url:http://localhost:8083}") String baseUrl,
                                @Value("${booking.payment.api-key:}") String apiKey, ObjectMapper mapper, MeterRegistry meters) {
        return new HttpPaymentClient(new ResilientHttp("payment", baseUrl, ResilienceSettings.defaults(), mapper, meters), apiKey);
    }

    // S22: the saga, wired (ADR-15)
    @Bean OutboxRepository outboxRepository(JdbcClient jdbc) { return new OutboxRepository(jdbc); }
    @Bean SagaRepository sagaRepository(JdbcClient jdbc, ObjectMapper mapper) { return new SagaRepository(jdbc, mapper); }
    @Bean BookingEvents bookingEvents(JdbcClient jdbc, OutboxRepository outbox, Clock clock) {
        return new BookingEvents(jdbc, outbox, clock);
    }

    @Bean
    SagaOrchestrator sagaOrchestrator(SagaRepository sagas, HoldService holds, RewardsClient rewards, PaymentClient payments,
                                      BookingEvents events, JdbcClient jdbc, Clock clock, DataSource dataSource, MeterRegistry meters,
                                      @Value("${booking.saga.lease:30s}") Duration lease,
                                      @Value("${booking.saga.attempts-before-compensating:5}") int attempts,
                                      @Value("${booking.saga.backoff-base:1s}") Duration backoffBase,
                                      @Value("${booking.saga.backoff-cap:5m}") Duration backoffCap,
                                      @Value("${booking.saga.extend-hold-by:5m}") Duration extendHoldBy) {
        return new SagaOrchestrator(sagas, List.of(
                new HoldInventoryStep(holds),
                new ReserveCoinsStep(rewards),
                new AuthorizePaymentStep(payments, holds, extendHoldBy),
                new IssueTicketStep(jdbc, holds, new PnrGenerator(), clock, dataSource),
                new CommitCoinsStep(rewards),
                new CapturePaymentStep(payments),
                new RefundPaymentStep(payments),
                new RefundCoinsStep(rewards),
                new ReleaseSeatsStep(holds)),
                new SagaBackoff(backoffBase, backoffCap, RandomGenerator.getDefault()), clock, dataSource, lease, attempts,
                meters, events);
    }

    /**
     * The recovery runner's workers (booking.saga.runner-threads, default 4; 1 = the original serial
     * loop). Bounded by the due batch (booking.saga.run-batch), so no queue limit is needed.
     */
    @Bean SagaRunner sagaRunner(SagaRepository sagas, SagaOrchestrator orchestrator, Clock clock,
                                @Value("${booking.saga.runner-threads:4}") int threads) {
        if (threads <= 1) {
            return new SagaRunner(sagas, orchestrator, clock);
        }
        AtomicInteger n = new AtomicInteger();
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "saga-runner-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        return new SagaRunner(sagas, orchestrator, clock, workers);
    }

    /** Small and bounded: when it is full the recovery runner starts the saga instead (at most one tick later). */
    @Bean(destroyMethod = "shutdown")
    ThreadPoolExecutor sagaKickoffPool(@Value("${booking.saga.kickoff-threads:4}") int threads) {
        AtomicInteger n = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256),
                r -> {
                    Thread t = new Thread(r, "saga-kickoff-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean SagaKickoff sagaKickoff(SagaOrchestrator orchestrator, ThreadPoolExecutor sagaKickoffPool,
                                  @Value("${booking.saga.max-steps-per-run:20}") int maxSteps) {
        return new SagaKickoff(orchestrator, sagaKickoffPool, maxSteps);
    }

    /** Seeds on startup and rolls the window forward daily. Off in tests that seed explicitly. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "booking.seed.enabled", havingValue = "true", matchIfMissing = true)
    static class Seeding {

        private final FlightSeeder seeder;
        private final Clock clock;
        private final ZoneId zone;
        private final int days;

        Seeding(FlightSeeder seeder, Clock clock, ZoneId bookingZone, @Value("${booking.seed.days:90}") int days) {
            this.seeder = seeder;
            this.clock = clock;
            this.zone = bookingZone;
            this.days = days;
        }

        @Bean
        ApplicationRunner seedOnStartup() {
            return args -> seedWindow();
        }

        @Scheduled(cron = "${booking.seed.cron:0 15 0 * * *}", zone = "${booking.seed.zone:Asia/Kolkata}")
        void seedWindow() {
            FlightSeeder.Result r = seeder.seed(LocalDate.now(clock.withZone(zone)), days);
            log.info("flight seeder: {} instances and {} fare buckets created for the next {} days",
                    r.instancesCreated(), r.bucketsCreated(), days);
        }
    }
}
