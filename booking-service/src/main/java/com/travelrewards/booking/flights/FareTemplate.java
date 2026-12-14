package com.travelrewards.booking.flights;

import java.util.List;

/**
 * The fare buckets every seeded flight gets (simulated RBD inventory, ADR-17). Price = the flight's
 * base fare x multiplier, where base fare = Rs 35 per scheduled minute, rounded to Rs 10.
 */
public record FareTemplate(String cabin, String fareClass, int seats, int multiplierPct) {

    public static final List<FareTemplate> DEFAULT = List.of(
            new FareTemplate("ECONOMY", "Q", 30, 100),
            new FareTemplate("ECONOMY", "M", 40, 140),
            new FareTemplate("ECONOMY", "Y", 50, 200),
            new FareTemplate("PREMIUM_ECONOMY", "W", 18, 250),
            new FareTemplate("BUSINESS", "J", 12, 500));

    static long baseFarePaise(int durationMin) {
        long paise = durationMin * 3_500L;
        return Math.round(paise / 1_000.0) * 1_000L;
    }

    long pricePaise(int durationMin) {
        return baseFarePaise(durationMin) * multiplierPct / 100;
    }
}
