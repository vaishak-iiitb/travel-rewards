package com.travelrewards.events.rewards;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Coins credited for a cleared card transaction. {@code contributions}
 * explains which rule (and version) produced how many coins (ADR-09
 * explainability); their sum equals {@code coins}.
 */
public record CoinsCreditedPayload(
        UUID userId,
        String externalTxnId,
        long coins,
        Instant expiresAt,
        List<Contribution> contributions) {

    public record Contribution(String ruleId, int ruleVersion, long coins) {}
}
