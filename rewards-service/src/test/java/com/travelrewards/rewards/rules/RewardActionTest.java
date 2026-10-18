package com.travelrewards.rewards.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RewardActionTest {

    // Expected values come from ADR-05 (1 coin = Rs 1 = 100 paise), worked by hand:
    //   10,000 paise * 5% = 500 paise  = 5 coins
    //   19,999 paise * 5% = 999 paise  = 9 coins (floors, not rounds to 10)
    //       99 paise * 5% =   4 paise  = 0 coins
    @Test
    void rateBpsPaysWholeCoinsAndFloorsPerAdr05() {
        RewardAction action = new RewardAction.RateBps(500); // 5%
        assertThat(action.computeCoins(10_000)).isEqualTo(5);
        assertThat(action.computeCoins(19_999)).isEqualTo(9);
        assertThat(action.computeCoins(99)).isZero();
    }

    @Test
    void flatCoinsIgnoresTransactionAmount() {
        RewardAction action = new RewardAction.FlatCoins(250);
        assertThat(action.computeCoins(1)).isEqualTo(250);
        assertThat(action.computeCoins(1_000_000)).isEqualTo(250);
    }
}
