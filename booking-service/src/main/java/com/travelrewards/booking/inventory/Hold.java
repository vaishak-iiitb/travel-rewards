package com.travelrewards.booking.inventory;

import java.time.Instant;
import java.util.UUID;

public record Hold(UUID id, UUID fareBucketId, UUID bookingId, int quantity, HoldStatus status,
                   Instant expiresAt, Instant hardExpiresAt) {}
