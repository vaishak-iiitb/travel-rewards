package com.travelrewards.e2e.support;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * The whole system, once per test JVM: Postgres (three databases, as ops/postgres/init.sql), Kafka
 * (cp-kafka 7.6.1, like the other Kafka tests), Redis, and the three services as OS processes on
 * free ports. Booking runs with shorter saga timings so the scenarios finish in seconds; every other
 * setting is the services' own default.
 */
public final class Stack {

    public static final String PAYMENT_API_KEY = "e2e-only-not-a-secret";

    private static Stack instance;

    public final PostgreSQLContainer<?> postgres;
    public final KafkaContainer kafka;
    public final GenericContainer<?> redis;
    public final ServiceProcess rewards;
    public final ServiceProcess payment;
    public final ServiceProcess booking;
    public final Path repoRoot;
    public final Db rewardsDb;
    public final Db bookingDb;
    public final Db paymentDb;

    public static synchronized Stack get() {
        if (instance == null) {
            instance = new Stack();
            Runtime.getRuntime().addShutdownHook(new Thread(instance::stopServices, "e2e-stack-stop"));
        }
        return instance;
    }

    @SuppressWarnings("resource")
    private Stack() {
        repoRoot = Path.of(System.getProperty("e2e.repoRoot", "..")).toAbsolutePath().normalize();
        Path rewardsJar = ServiceProcess.requireJar(repoRoot, "rewards-service");
        Path paymentJar = ServiceProcess.requireJar(repoRoot, "payment-simulator");
        Path bookingJar = ServiceProcess.requireJar(repoRoot, "booking-service");

        postgres = new PostgreSQLContainer<>("postgres:16-alpine")
                .withCopyFileToContainer(MountableFile.forHostPath(repoRoot.resolve("ops/postgres/init.sql")),
                        "/docker-entrypoint-initdb.d/00-init.sql");
        kafka = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));
        redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        postgres.start();
        kafka.start();
        redis.start();

        Path work = repoRoot.resolve("e2e-tests/target/e2e");
        Path logs = work.resolve("logs");
        Path keys;
        try {
            Files.createDirectories(logs);
            keys = Keys.generate(work.resolve("keys"));
        } catch (IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }

        String pg = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/";
        Map<String, String> common = new HashMap<>(Map.of(
                "DB_USER", postgres.getUsername(),
                "DB_PASSWORD", postgres.getPassword(),
                "REDIS_HOST", redis.getHost(),
                "REDIS_PORT", Integer.toString(redis.getMappedPort(6379)),
                "KAFKA_BOOTSTRAP_SERVERS", kafka.getBootstrapServers(),
                "AUTH_KEYS_DIR", keys.toString()));
        int rewardsPort = freePort();
        int paymentPort = freePort();
        int bookingPort = freePort();

        // The S25 rate limits stay on (Redis is up), raised so that ~25 logins from 127.0.0.1 and many
        // bookings per user fit: these scenarios test faults, not limits (RateLimitIntegrationTest does).
        rewards = new ServiceProcess("rewards", rewardsJar, rewardsPort,
                with(common, "DB_URL", pg + "rewards_db"), List.of(
                        "--rewards.ratelimit.login.burst=1000", "--rewards.ratelimit.login.per-minute=6000",
                        "--rewards.ratelimit.register.burst=1000", "--rewards.ratelimit.register.per-minute=6000"), logs);
        payment = new ServiceProcess("payment", paymentJar, paymentPort,
                with(with(common, "DB_URL", pg + "payment_db"), "PAYMENT_API_KEY", PAYMENT_API_KEY), List.of(), logs);
        Map<String, String> bookingEnv = with(common, "DB_URL", pg + "booking_db");
        bookingEnv.put("REWARDS_BASE_URL", "http://localhost:" + rewardsPort);
        bookingEnv.put("PAYMENT_BASE_URL", "http://localhost:" + paymentPort);
        bookingEnv.put("PAYMENT_API_KEY", PAYMENT_API_KEY);
        booking = new ServiceProcess("booking", bookingJar, bookingPort, bookingEnv, List.of(
                "--booking.saga.lease=5s",
                "--booking.saga.backoff-base=250ms",
                "--booking.saga.backoff-cap=2s",
                "--booking.saga.attempts-before-compensating=10",
                "--booking.saga.run-interval=250ms",
                "--booking.hold.sweep-interval=1s",
                "--booking.ratelimit.create-booking.burst=1000", "--booking.ratelimit.create-booking.per-minute=6000",
                "--booking.ratelimit.search.burst=1000", "--booking.ratelimit.search.per-minute=6000",
                "--booking.ratelimit.api.burst=1000", "--booking.ratelimit.api.per-minute=6000",
                "--booking.velocity.max-cash-paise=1000000000000"), logs);

        rewardsDb = new Db(pg + "rewards_db", postgres.getUsername(), postgres.getPassword());
        bookingDb = new Db(pg + "booking_db", postgres.getUsername(), postgres.getPassword());
        paymentDb = new Db(pg + "payment_db", postgres.getUsername(), postgres.getPassword());

        rewards.start();
        payment.start();
        booking.start();
    }

    public Path work() {
        return repoRoot.resolve("e2e-tests/target/e2e");
    }

    /** Freezes the Kafka broker (docker pause): clients see a broker that accepts nothing. */
    public void pauseKafka() {
        DockerClientFactory.instance().client().pauseContainerCmd(kafka.getContainerId()).exec();
    }

    public void unpauseKafka() {
        DockerClientFactory.instance().client().unpauseContainerCmd(kafka.getContainerId()).exec();
    }

    private void stopServices() {
        for (ServiceProcess p : new ServiceProcess[] {booking, payment, rewards}) {
            if (p != null) {
                p.kill();
            }
        }
    }

    private static Map<String, String> with(Map<String, String> base, String k, String v) {
        Map<String, String> m = new HashMap<>(base);
        m.put(k, v);
        return m;
    }

    private static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
