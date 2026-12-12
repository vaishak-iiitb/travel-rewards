package com.travelrewards.events.booking;

import java.time.Instant;
import java.util.UUID;

/** A booking failed and was fully compensated. {@code reason} is the saga's failure_reason, e.g. PAYMENT_DECLINED: insufficient_funds. */
public record BookingFailedPayload(UUID bookingId, UUID userId, String reason, Instant failedAt) {}
