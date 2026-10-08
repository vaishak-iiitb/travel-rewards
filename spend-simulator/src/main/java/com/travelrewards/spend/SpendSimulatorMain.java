package com.travelrewards.spend;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * CLI entry point. Ensures the Kafka topics exist, generates a deterministic
 * (seeded) sequence of card-transaction events, publishes them all, and
 * prints a summary. Run against the Compose stack from S1:
 * {@code mvn -pl spend-simulator exec:java -Dexec.mainClass=com.travelrewards.spend.SpendSimulatorMain}
 * or via the packaged jar: {@code java -jar spend-simulator/target/spend-simulator-0.1.0-SNAPSHOT.jar --count=500}
 */
public final class SpendSimulatorMain {

    private SpendSimulatorMain() {}

    public static void main(String[] args) {
        SimulatorConfig config = SimulatorConfig.parse(args);
        System.out.println("spend-simulator starting: " + config);

        KafkaTopics.ensureExist(config.bootstrapServers());
        System.out.println("Topics ready: " + KafkaTopics.CARD_TRANSACTIONS + " (and retry/DLQ tiers)");

        List<GeneratedEvent> events = new SpendEventSequenceGenerator(config).generate();

        try (KafkaEventPublisher publisher = new KafkaEventPublisher(config.bootstrapServers())) {
            for (GeneratedEvent event : events) {
                publisher.publish(event);
            }
            publisher.flush();
        }

        Map<String, Long> countsByType = events.stream()
                .collect(Collectors.groupingBy(GeneratedEvent::eventType, Collectors.counting()));
        System.out.println("Published " + events.size() + " events for " + config.transactionCount() + " transactions:");
        countsByType.forEach((type, count) -> System.out.println("  " + type + ": " + count));
    }
}
