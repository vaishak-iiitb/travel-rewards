package com.travelrewards.booking.bookings;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** One booking as its owner sees it. {@code timeline} is the saga's step log, oldest first. */
public record BookingView(UUID id, BookingStatus status, String pnr, Flight flight, int passengerCount,
                          List<Passenger> passengers, long totalPaise, long coinsUsed, long cashPaise,
                          String failureReason, Instant createdAt, Instant updatedAt, Saga saga,
                          @JsonInclude(JsonInclude.Include.ALWAYS) List<Step> timeline) {

    public record Flight(UUID fareBucketId, String flightNo, String origin, String destination,
                         Instant departureAt, Instant arrivalAt, String cabin, String fareClass) {}

    public record Passenger(String firstName, String lastName, LocalDate dob, String gender) {}

    public record Saga(String state, int attempt, Instant nextRetryAt) {}

    public record Step(String step, String direction, String outcome, String detail, Instant at) {}

    /** A row of GET /api/bookings. */
    public record Summary(UUID id, BookingStatus status, String pnr, String flightNo, String origin, String destination,
                          Instant departureAt, int passengerCount, long totalPaise, long coinsUsed, long cashPaise,
                          Instant createdAt) {}

    public record Page<T>(List<T> items, @JsonInclude(JsonInclude.Include.ALWAYS) String nextCursor) {}
}
