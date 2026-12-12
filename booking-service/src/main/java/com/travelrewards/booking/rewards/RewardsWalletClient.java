package com.travelrewards.booking.rewards;

import java.util.OptionalLong;

/** Reads a user's spendable coins from rewards-service, on the user's own access token. */
public interface RewardsWalletClient {

    /**
     * @return the coins available now, or empty if rewards could not answer (timeout, 5xx, network).
     * @throws com.travelrewards.commons.error.UnauthorizedException if rewards rejects the token
     *         (expired, or revoked by logout, which booking alone cannot see)
     */
    OptionalLong availableCoins(String userAccessToken);
}
