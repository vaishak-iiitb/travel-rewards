package com.travelrewards.spend;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Parsed CLI flags. Hand-rolled {@code --key=value} parsing rather than a
 * CLI-argument library, for the same reason {@code events-contract} avoided
 * a schema-validation library: a tiny, fully-in-our-control parser beats a
 * new unverified Maven dependency for a handful of flags.
 *
 * <p>Usage: {@code --bootstrap-servers=localhost:9092 --users=50 --count=1000
 * --refund-pct=0.05 --duplicate-pct=0.02 --out-of-order-pct=0.03 --seed=42}
 *
 * <p>{@code --user-ids=<uuid>,<uuid>} (S13) spends for those users instead of {@code --users}
 * random ones, so a demo can earn coins for a user registered through the API.
 */
public record SimulatorConfig(
        String bootstrapServers,
        int userCount,
        int transactionCount,
        double refundPct,
        double duplicatePct,
        double outOfOrderPct,
        long seed,
        List<UUID> userIds) {

    public SimulatorConfig {
        userIds = userIds == null ? List.of() : List.copyOf(userIds);
    }

    /** Random users (the pre-S13 shape). */
    public SimulatorConfig(String bootstrapServers, int userCount, int transactionCount, double refundPct,
                           double duplicatePct, double outOfOrderPct, long seed) {
        this(bootstrapServers, userCount, transactionCount, refundPct, duplicatePct, outOfOrderPct, seed, List.of());
    }

    public static SimulatorConfig parse(String[] args) {
        Map<String, String> flags = new HashMap<>();
        for (String arg : args) {
            if (arg.startsWith("--") && arg.contains("=")) {
                int eq = arg.indexOf('=');
                flags.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        return new SimulatorConfig(
                flags.getOrDefault("bootstrap-servers", "localhost:9092"),
                Integer.parseInt(flags.getOrDefault("users", "20")),
                Integer.parseInt(flags.getOrDefault("count", "100")),
                Double.parseDouble(flags.getOrDefault("refund-pct", "0.05")),
                Double.parseDouble(flags.getOrDefault("duplicate-pct", "0.02")),
                Double.parseDouble(flags.getOrDefault("out-of-order-pct", "0.03")),
                Long.parseLong(flags.getOrDefault("seed", String.valueOf(System.currentTimeMillis()))),
                parseUserIds(flags.get("user-ids")));
    }

    static List<UUID> parseUserIds(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        try {
            return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(UUID::fromString).toList();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("--user-ids must be comma-separated UUIDs: " + csv, e);
        }
    }
}
