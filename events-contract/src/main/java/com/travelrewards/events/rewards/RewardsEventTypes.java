package com.travelrewards.events.rewards;

/** Topic and event-type names for events the rewards-service publishes (via its outbox, ADR-13). */
public final class RewardsEventTypes {
    public static final String TOPIC = "rewards.events.v1";
    public static final String COINS_CREDITED = "rewards.coins.credited";
    public static final String COINS_CLAWED_BACK = "rewards.coins.clawed_back";
    /** S11: unspent coins whose lots passed expires_at were removed by the expiry job. */
    public static final String COINS_EXPIRED = "rewards.coins.expired";

    private RewardsEventTypes() {}
}
