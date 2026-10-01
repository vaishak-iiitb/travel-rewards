package com.travelrewards.rewards.wallet;

import java.util.UUID;

/** One row of {@code coin_lot_allocations}: records that {@code amount} coins of a reservation came from a specific lot, so {@link ReservationService#release} can restore the exact lots a reservation consumed. */
public record CoinLotAllocation(UUID reservationId, UUID lotId, long amount) {}
