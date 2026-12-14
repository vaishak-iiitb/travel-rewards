package com.travelrewards.events.rewards;

import java.time.Instant;
import java.util.UUID;

/**
 * Payload of {@link RewardsEventTypes#COINS_EXPIRED}: the expiry job removed
 * {@code coins} unspent coins from {@code lots} lots of this user (FR-R6).
 */
public record CoinsExpiredPayload(UUID userId, long coins, int lots, Instant expiredAt) {
}
