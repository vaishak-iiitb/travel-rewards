package com.travelrewards.events.rewards;

import java.util.UUID;

/**
 * Coins taken back after a card refund. {@code clawedBackCoins} may be less
 * than {@code requestedCoins} when the user already spent some of them;
 * the difference is reported as {@code shortfallCoins}, never dropped silently.
 */
public record CoinsClawedBackPayload(
        UUID userId,
        String externalTxnId,
        long requestedCoins,
        long clawedBackCoins,
        long shortfallCoins) {}
