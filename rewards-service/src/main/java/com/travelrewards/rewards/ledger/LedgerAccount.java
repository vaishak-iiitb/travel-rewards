package com.travelrewards.rewards.ledger;

import java.util.UUID;

/** A row of {@code ledger_accounts}. {@code userId} is null for system accounts (e.g. SYS:REWARDS_EXPENSE). */
public record LedgerAccount(UUID id, String code, AccountType type, UUID userId) {

    public static String userCoinsCode(UUID userId) {
        return "USER:" + userId + ":COINS";
    }
}
