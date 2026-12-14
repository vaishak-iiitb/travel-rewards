package com.travelrewards.events.booking;

import java.time.Instant;
import java.util.UUID;

/** A booking is confirmed. Amounts in paise; coins are whole coins (1 coin = 100 paise). */
public record BookingConfirmedPayload(
        UUID bookingId,
        UUID userId,
        String pnr,
        UUID fareBucketId,
        int passengers,
        long totalPaise,
        long coinsUsed,
        long cashPaise,
        Instant confirmedAt) {}
