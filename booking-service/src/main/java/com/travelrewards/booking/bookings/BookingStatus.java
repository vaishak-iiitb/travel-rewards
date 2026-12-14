package com.travelrewards.booking.bookings;

/**
 * PENDING until the saga ends: CONFIRMED (ticketed) or FAILED (compensated). A CONFIRMED booking the
 * user cancels is CANCELLING while its cancellation saga refunds, then CANCELLED (S27).
 */
public enum BookingStatus { PENDING, CONFIRMED, FAILED, CANCELLING, CANCELLED }
