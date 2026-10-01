package com.travelrewards.rewards.wallet;

import java.util.UUID;

/** A row of {@code coin_wallets}: the cached, O(1)-readable balance. Invariant 3 (blueprint 2.3): available == sum(unexpired lot.remaining). */
public record Wallet(UUID userId, long available, long reserved, long version) {}
