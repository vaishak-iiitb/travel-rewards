package com.travelrewards.events.cardtxn;

import java.util.UUID;

/**
 * The payload shape shared by all four card-transaction lifecycle events
 * (AUTHORIZED, CLEARED, REVERSED, REFUNDED) - which stage a given event
 * represents is carried by the envelope's {@code eventType}, not by having
 * four different payload shapes. Mirrors the {@code card_transactions}
 * columns used by every stage of the lifecycle.
 */
public record CardTransactionPayload(
        String externalTxnId,
        UUID cardId,
        UUID userId,
        String merchantName,
        String mcc,
        String category,
        long amountPaise,
        String currency) {}
