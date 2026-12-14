package com.travelrewards.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.e2e.support.Api;
import com.travelrewards.e2e.support.Invariants;
import com.travelrewards.e2e.support.Stack;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInfo;

/**
 * Base for the scenarios. One running stack per JVM; each scenario leaves it healthy (services up and
 * unfrozen, chaos off, Kafka running) even when it fails, so one failure does not cascade, and ends by
 * checking all six invariants across the three databases.
 */
abstract class E2ETest {

    static final Duration OUTCOME = Duration.ofSeconds(90);
    static final Duration QUIESCE = Duration.ofSeconds(90);

    static Stack stack;
    static Api api;
    static Invariants invariants;

    @BeforeAll
    static void stackUp() {
        stack = Stack.get();
        api = new Api(stack);
        invariants = new Invariants(stack);
    }

    @AfterEach
    void heal() {
        try {
            stack.unpauseKafka();
        } catch (RuntimeException notPaused) {
            // fine
        }
        for (var p : new com.travelrewards.e2e.support.ServiceProcess[] {stack.rewards, stack.payment, stack.booking}) {
            p.thaw();
            if (!p.alive()) {
                p.start();
            }
        }
        api.chaosOff();
    }

    void assertInvariants(TestInfo info) {
        invariants.assertAll(getClass().getSimpleName() + "." + info.getTestMethod().orElseThrow().getName(), QUIESCE);
    }

    static UUID id(Api.Response created) {
        return UUID.fromString(created.body().path("id").asText());
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static String status(JsonNode booking) {
        return booking.path("status").asText();
    }
}
