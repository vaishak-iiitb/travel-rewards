package com.travelrewards.rewards.wallet;

import java.time.Instant;
import java.util.UUID;

/**
 * A TCC-style hold on coins for a pending purchase (ADR-15: this project
 * uses TCC semantics for coins and payment inside an orchestrated saga).
 * {@code bookingRef} is the idempotency key - {@code UNIQUE(booking_ref)} on
 * {@code coin_reservations} means the saga's "reserve coins" step can retry
 * with the same booking reference any number of times and only ever create
 * one reservation.
 */
public record CoinReservation(
        UUID id,
        UUID userId,
        String bookingRef,
        long amount,
        ReservationStatus status,
        Instant expiresAt) {}
