package com.travelrewards.booking.clients;

import java.util.UUID;

/** Port to rewards-service's internal coin reservations (TCC). booking_ref is the booking id. */
public interface RewardsClient {

    record Reservation(UUID reservationId, String status, long amount) {}

    /** outcome: RELEASED, ALREADY_RELEASED or NOTHING_TO_RELEASE (all mean "no coins held for this booking"). */
    record Release(String outcome) {}

    RemoteResult<Reservation> reserve(UUID userId, long coins, String bookingRef, String idempotencyKey);

    RemoteResult<Reservation> commit(UUID reservationId, String idempotencyKey);

    RemoteResult<Release> releaseByBookingRef(String bookingRef, String idempotencyKey);
}
