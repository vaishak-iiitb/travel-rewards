package com.travelrewards.events.cardtxn;

/** The four lifecycle event types (FR-R1), used as {@link com.travelrewards.events.EventEnvelope#eventType}. */
public final class CardTransactionEventTypes {
    public static final String AUTHORIZED = "card.transaction.authorized";
    public static final String CLEARED = "card.transaction.cleared";
    public static final String REVERSED = "card.transaction.reversed";
    public static final String REFUNDED = "card.transaction.refunded";

    private CardTransactionEventTypes() {}
}
