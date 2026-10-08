package com.travelrewards.spend;

import java.util.HashMap;
import java.util.Map;

/**
 * Parsed CLI flags. Hand-rolled {@code --key=value} parsing rather than a
 * CLI-argument library, for the same reason {@code events-contract} avoided
 * a schema-validation library: a tiny, fully-in-our-control parser beats a
 * new unverified Maven dependency for a handful of flags.
 *
 * <p>Usage: {@code --bootstrap-servers=localhost:9092 --users=50 --count=1000
 * --refund-pct=0.05 --duplicate-pct=0.02 --out-of-order-pct=0.03 --seed=42}
 */
public record SimulatorConfig(
        String bootstrapServers,
        int userCount,
        int transactionCount,
        double refundPct,
        double duplicatePct,
        double outOfOrderPct,
        long seed) {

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
                Long.parseLong(flags.getOrDefault("seed", String.valueOf(System.currentTimeMillis()))));
    }
}
