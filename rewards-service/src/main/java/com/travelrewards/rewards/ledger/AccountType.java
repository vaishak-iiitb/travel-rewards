package com.travelrewards.rewards.ledger;

/**
 * Matches the {@code CHECK (type IN (...))} constraint on {@code ledger_accounts}.
 * LIABILITY is what a user's coin account is - the platform owes the user
 * these coins. EXPENSE/REVENUE/CONTRA are system accounts (e.g.
 * SYS:REWARDS_EXPENSE) used as the other side of a posting. This project
 * never computes a "natural balance sign" per type in code (no debit-normal
 * vs credit-normal logic) - {@link LedgerService#balanceOf} always returns
 * raw (credits - debits) and callers interpret it per account type, per
 * ADR-06's posting-pattern table.
 */
public enum AccountType {
    LIABILITY,
    EXPENSE,
    REVENUE,
    CONTRA
}
