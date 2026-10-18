package com.travelrewards.rewards.txn;

import java.util.UUID;

/** One row of {@code card_transactions}. Immutable; {@link #withStatus} returns a copy. */
public record CardTransactionRecord(
        UUID id,
        String externalTxnId,
        UUID cardId,
        UUID userId,
        String merchantName,
        String mcc,
        String category,
        long amountPaise,
        String currency,
        TxnStatus status,
        long version) {

    public CardTransactionRecord withStatus(TxnStatus newStatus) {
        return new CardTransactionRecord(id, externalTxnId, cardId, userId, merchantName, mcc, category,
                amountPaise, currency, newStatus, version);
    }
}
