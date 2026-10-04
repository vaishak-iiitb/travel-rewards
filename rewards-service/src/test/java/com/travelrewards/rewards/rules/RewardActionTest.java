package com.travelrewards.rewards.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RewardActionTest {

    @Test
    void rateBpsFloorsLikeMoneyPercentBps() {
        RewardAction action = new RewardAction.RateBps(500); // 5%
        assertThat(action.computeCoins(10_000)).isEqualTo(500);
        assertThat(action.computeCoins(99)).isEqualTo(4); // floors, not rounds
    }

    @Test
    void flatCoinsIgnoresTransactionAmount() {
        RewardAction action = new RewardAction.FlatCoins(250);
        assertThat(action.computeCoins(1)).isEqualTo(250);
        assertThat(action.computeCoins(1_000_000)).isEqualTo(250);
    }
}
