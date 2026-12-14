package com.travelrewards.booking.clients;

import java.util.UUID;

/** Port to rewards-service's internal coin reservations (TCC). booking_ref is the booking id. */
public interface RewardsClient {

    record Reservation(UUID reservationId, String status, long amount) {}

    /** outcome: RELEASED, ALREADY_RELEASED or NOTHING_TO_RELEASE (all mean "no coins held for this booking"). */
    record Release(String outcome) {}

    /** {@code ttlSeconds}: how long rewards keeps the coins reserved (30..3600). */
    RemoteResult<Reservation> reserve(UUID userId, long coins, String bookingRef, int ttlSeconds, String idempotencyKey);

    RemoteResult<Reservation> commit(UUID reservationId, String idempotencyKey);

    RemoteResult<Release> releaseByBookingRef(String bookingRef, String idempotencyKey);

    /** outcome: REFUNDED or ALREADY_REFUNDED (both mean "the coins are back"). */
    record Refund(String outcome) {}

    /** S27 cancellation: give back the coins of the booking's COMMITTED reservation. */
    RemoteResult<Refund> refundByBookingRef(String bookingRef, String idempotencyKey);
}
