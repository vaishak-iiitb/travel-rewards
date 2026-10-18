package com.travelrewards.rewards.txn;

import com.travelrewards.events.cardtxn.CardTransactionEventTypes;

/** The four card-transaction lifecycle events (FR-R1), bound to their wire names. */
public enum TxnEventType {
    AUTHORIZED(CardTransactionEventTypes.AUTHORIZED),
    CLEARED(CardTransactionEventTypes.CLEARED),
    REVERSED(CardTransactionEventTypes.REVERSED),
    REFUNDED(CardTransactionEventTypes.REFUNDED);

    private final String wireName;

    TxnEventType(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }

    /** @throws IllegalArgumentException for null or any unknown event type (a poison message - S10 sends it to the DLQ) */
    public static TxnEventType fromWireName(String wireName) {
        for (TxnEventType t : values()) {
            if (t.wireName.equals(wireName)) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown card transaction event type: " + wireName);
    }
}
