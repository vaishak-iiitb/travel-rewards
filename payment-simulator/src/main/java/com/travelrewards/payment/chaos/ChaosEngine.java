package com.travelrewards.payment.chaos;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Random;
import java.util.function.LongConsumer;

/**
 * Decides, per request, which failures to inject. Every request draws exactly three numbers in a
 * fixed order (error, decline, drop), whatever the settings or the operation, so the outcome of
 * request N depends only on the seed and N: tests set a seed and get the same failures every run.
 * Webhook duplication uses a second RNG, so background deliveries never shift request outcomes.
 * Determinism holds for requests that arrive one at a time; concurrent requests draw in arrival order.
 */
public class ChaosEngine {

    public record Roll(boolean fail, boolean decline, boolean dropResponse) {}

    private final MeterRegistry meters;
    private final LongConsumer sleeper;
    private ChaosSettings settings;
    private Random requests;
    private Random webhooks;

    public ChaosEngine(ChaosSettings initial, MeterRegistry meters, LongConsumer sleeper) {
        this.meters = meters;
        this.sleeper = sleeper;
        update(initial);
    }

    public static LongConsumer threadSleep() {
        return ms -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    public synchronized void update(ChaosSettings next) {
        this.settings = next;
        this.requests = new Random(next.seed());
        this.webhooks = new Random(next.seed() ^ 0x5DEECE66DL);
    }

    public synchronized ChaosSettings settings() {
        return settings;
    }

    public synchronized Roll roll() {
        Roll roll = new Roll(requests.nextDouble() < settings.errorPct(),
                requests.nextDouble() < settings.declinePct(),
                requests.nextDouble() < settings.dropResponsePct());
        if (roll.fail()) {
            meters.counter("payment.chaos.injected", "kind", "error").increment();
        }
        if (roll.dropResponse()) {
            meters.counter("payment.chaos.injected", "kind", "drop_response").increment();
        }
        return roll;
    }

    public synchronized boolean duplicateWebhook() {
        boolean dup = webhooks.nextDouble() < settings.duplicateWebhookPct();
        if (dup) {
            meters.counter("payment.chaos.injected", "kind", "duplicate_webhook").increment();
        }
        return dup;
    }

    /** Outside the lock: a slow request must not stall the others' rolls. */
    public void addLatency() {
        long ms = settings().latencyMs();
        if (ms > 0) {
            sleeper.accept(ms);
        }
    }

    public void holdResponse() {
        sleeper.accept(settings().dropResponseHoldMs());
    }
}
