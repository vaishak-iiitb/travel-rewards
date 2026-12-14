package com.travelrewards.rewards.wallet;

/** Matches the {@code CHECK (status IN (...))} constraint on {@code coin_reservations}. Legal transitions: RESERVED -> COMMITTED, RESERVED -> RELEASED, RESERVED -> EXPIRED (S17's sweeper), COMMITTED -> REFUNDED (a confirmed booking cancelled, S27). Nothing else transitions out of a terminal state. */
public enum ReservationStatus {
    RESERVED,
    COMMITTED,
    RELEASED,
    EXPIRED,
    REFUNDED
}
