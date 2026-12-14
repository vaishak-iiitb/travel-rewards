package com.travelrewards.booking.jobs;

import com.travelrewards.booking.inventory.HoldService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * Expires due holds and gives their seats back (ADR-18). Each batch is one transaction: claim up to
 * {@code batchSize} due ACTIVE holds with FOR UPDATE SKIP LOCKED, mark them EXPIRED, restore the
 * counters. Concurrent sweepers (several service instances) take disjoint rows and never wait on
 * each other; a saga confirming a hold at the same moment either wins the row lock (the sweeper
 * skips it) or finds it EXPIRED (confirm updates 0 rows). One run drains up to {@code maxBatches}.
 */
public class HoldSweeper {

    private final HoldService holds;
    private final int batchSize;
    private final int maxBatches;
    private final Counter swept;
    private final Timer duration;

    public HoldSweeper(HoldService holds, int batchSize, int maxBatches, MeterRegistry meters) {
        this.holds = holds;
        this.batchSize = batchSize;
        this.maxBatches = maxBatches;
        this.swept = Counter.builder("booking.holds.swept").description("holds expired by the sweeper").register(meters);
        this.duration = Timer.builder("booking.holds.sweep.duration").register(meters);
    }

    /** @return holds expired in this run */
    public int sweep() {
        return duration.record(() -> {
            int total = 0;
            for (int i = 0; i < maxBatches; i++) {
                var batch = holds.expireDue(batchSize);
                total += batch.size();
                swept.increment(batch.size());
                if (batch.size() < batchSize) {
                    break;
                }
            }
            return total;
        });
    }
}
