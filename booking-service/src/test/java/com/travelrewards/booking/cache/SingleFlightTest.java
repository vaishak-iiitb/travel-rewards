package com.travelrewards.booking.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Stampede guard: many concurrent misses on one key, one load. Break-it: calling the loader directly gives 50 loads. */
class SingleFlightTest {

    @Test
    void concurrentCallersForOneKeyShareOneLoad() throws Exception {
        SingleFlight<String> flight = new SingleFlight<>();
        AtomicInteger loads = new AtomicInteger();
        int threads = 50;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return flight.run("search:v1:DEL:BOM", () -> {
                        loads.incrementAndGet();
                        sleep(200);
                        return "rows";
                    });
                }));
            }
            for (Future<String> f : results) {
                assertThat(f.get(10, TimeUnit.SECONDS)).isEqualTo("rows");
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(loads.get()).isEqualTo(1);
        assertThat(flight.inflightCount()).isZero();
    }

    @Test
    void differentKeysLoadIndependently() {
        SingleFlight<String> flight = new SingleFlight<>();
        assertThat(flight.run("a", () -> "A")).isEqualTo("A");
        assertThat(flight.run("b", () -> "B")).isEqualTo("B");
    }

    @Test
    void aFailedLoadFailsItsWaitersAndTheNextCallLoadsAgain() throws Exception {
        SingleFlight<String> flight = new SingleFlight<>();
        CyclicBarrier started = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> leader = pool.submit(() -> flight.run("k", () -> {
                await(started);
                sleep(200);
                throw new IllegalStateException("db down");
            }));
            await(started);
            Future<String> waiter = pool.submit(() -> flight.run("k", () -> "should not run"));
            assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS)).hasRootCauseInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> waiter.get(5, TimeUnit.SECONDS)).hasRootCauseMessage("db down");
        } finally {
            pool.shutdownNow();
        }
        assertThat(flight.run("k", () -> "recovered")).isEqualTo("recovered");
    }

    private static void await(CyclicBarrier b) {
        try {
            b.await(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
