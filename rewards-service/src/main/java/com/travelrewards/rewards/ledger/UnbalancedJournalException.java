package com.travelrewards.rewards.ledger;

import com.travelrewards.commons.error.ValidationException;

/** A journal was posted whose debit total did not equal its credit total. This must never reach the database. */
public class UnbalancedJournalException extends ValidationException {
    public UnbalancedJournalException(long totalDebit, long totalCredit) {
        super("LEDGER_UNBALANCED_JOURNAL",
                "Journal is not balanced: total debit=%d, total credit=%d".formatted(totalDebit, totalCredit));
    }
}
