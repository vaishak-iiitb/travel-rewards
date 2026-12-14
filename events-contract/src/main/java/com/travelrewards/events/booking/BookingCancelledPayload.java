package com.travelrewards.events.booking;

import java.time.Instant;
import java.util.UUID;

/**
 * A confirmed booking was cancelled and its cancellation saga finished: the seats are back on sale,
 * {@code coinsRefunded} coins are back in the user's wallet and {@code cashRefundedPaise} was refunded
 * to the (simulated) card.
 */
public record BookingCancelledPayload(UUID bookingId, UUID userId, String pnr, long coinsRefunded,
                                      long cashRefundedPaise, Instant cancelledAt) {}
