package com.travelrewards.rewards.txn;

/** Lifecycle state of a card transaction; mirrors the CHECK constraint on card_transactions.status. */
public enum TxnStatus {
    AUTHORIZED, CLEARED, REVERSED, REFUNDED, DECLINED
}
