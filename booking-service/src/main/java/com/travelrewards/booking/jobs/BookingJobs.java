package com.travelrewards.booking.jobs;

import com.travelrewards.booking.inventory.HoldService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Background jobs. Off with booking.jobs.enabled=false (tests drive the sweeper directly). */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "booking.jobs.enabled", havingValue = "true", matchIfMissing = true)
public class BookingJobs {

    private static final Logger log = LoggerFactory.getLogger(BookingJobs.class);

    private final HoldSweeper sweeper;

    public BookingJobs(HoldService holds, MeterRegistry meters, JdbcClient jdbc,
                       @Value("${booking.hold.sweep-batch:100}") int batch,
                       @Value("${booking.hold.sweep-max-batches:20}") int maxBatches) {
        this.sweeper = new HoldSweeper(holds, batch, maxBatches, meters);
        Gauge.builder("booking.holds.active", () -> jdbc.sql("SELECT COUNT(*) FROM holds WHERE status = 'ACTIVE'")
                        .query(Long.class).single())
                .description("ACTIVE holds right now").register(meters);
    }

    @Bean
    HoldSweeper holdSweeper() {
        return sweeper;
    }

    @Scheduled(fixedDelayString = "${booking.hold.sweep-interval:5s}", initialDelayString = "${booking.hold.sweep-interval:5s}")
    void sweepHolds() {
        try {
            int n = sweeper.sweep();
            if (n > 0) {
                log.info("hold sweeper expired {} holds", n);
            }
        } catch (RuntimeException e) {
            log.warn("hold sweep failed; next run retries: {}", e.toString());
        }
    }
}
