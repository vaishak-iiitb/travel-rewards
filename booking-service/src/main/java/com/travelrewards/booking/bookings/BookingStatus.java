package com.travelrewards.booking.bookings;

/** PENDING until the saga ends: CONFIRMED (ticketed) or FAILED (compensated). CANCELLED is user-initiated, later. */
public enum BookingStatus { PENDING, CONFIRMED, FAILED, CANCELLED }
