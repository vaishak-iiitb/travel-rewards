package com.travelrewards.rewards.ledger;

import java.util.List;

/**
 * A journal describes one business event as a balanced set of ledger
 * entries. {@code sourceType}+{@code sourceId} is the idempotency key
 * ({@code UNIQUE(source_type, source_id)} on {@code ledger_journals}) - e.g.
 * sourceType {@code "EARN"}, sourceId the {@code card_transaction} id, so
 * reprocessing the same cleared transaction can never post coins twice.
 *
 * <p>{@link #assertBalanced()} is checked in Java, before any SQL runs, so a
 * bug that would violate the ledger invariant fails fast with a clear
 * exception instead of ever reaching Postgres. Invariant 2 (blueprint 2.3):
 * for every journal, sum(debit) = sum(credit).
 */
public record Journal(String sourceType, String sourceId, List<Entry> entries) {

    public Journal {
        entries = List.copyOf(entries);
        if (entries.size() < 2) {
            throw new IllegalArgumentException("A journal needs at least 2 entries (one debit, one credit), got: " + entries.size());
        }
    }

    public void assertBalanced() {
        long totalDebit = entries.stream().filter(e -> e.direction() == Direction.DEBIT).mapToLong(Entry::amount).sum();
        long totalCredit = entries.stream().filter(e -> e.direction() == Direction.CREDIT).mapToLong(Entry::amount).sum();
        if (totalDebit != totalCredit) {
            throw new UnbalancedJournalException(totalDebit, totalCredit);
        }
    }
}
