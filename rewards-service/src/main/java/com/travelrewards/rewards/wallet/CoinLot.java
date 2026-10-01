package com.travelrewards.rewards.wallet;

import java.time.Instant;
import java.util.UUID;

/**
 * A batch of coins earned together, with its own expiry. Redemption consumes
 * the earliest-expiring lots first (FEFO) - built in S6. {@code
 * sourceJournalId} links back to the ledger journal that created this lot,
 * and doubles as the idempotency check in {@link WalletService#credit}: if a
 * lot already exists for a journal id, that credit was already applied.
 */
public record CoinLot(
        UUID id,
        UUID userId,
        long original,
        long remaining,
        Instant earnedAt,
        Instant expiresAt,
        UUID sourceJournalId) {}
