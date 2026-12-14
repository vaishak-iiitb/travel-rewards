package com.travelrewards.events.booking;

/** Topic and event-type names for events booking-service publishes (via its outbox, ADR-13). Key: booking id. */
public final class BookingEventTypes {
    public static final String TOPIC = "booking.events.v1";
    /** The saga reached CONFIRMED: ticketed, coins committed, payment captured. */
    public static final String BOOKING_CONFIRMED = "booking.confirmed";
    /** The saga reached COMPENSATED: nothing is held, reserved or authorized for this booking. */
    public static final String BOOKING_FAILED = "booking.failed";
    /** A confirmed booking was cancelled (S27): seats back, coins and cash refunded. Follows its booking.confirmed. */
    public static final String BOOKING_CANCELLED = "booking.cancelled";

    private BookingEventTypes() {}
}
