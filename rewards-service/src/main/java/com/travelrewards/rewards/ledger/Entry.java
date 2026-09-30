package com.travelrewards.rewards.ledger;

import java.util.UUID;

/**
 * One line of a {@link Journal}. {@code amount} is always positive - the
 * sign of a movement is carried entirely by {@link Direction}, never by a
 * negative amount (matches the {@code CHECK (amount > 0)} constraint on
 * {@code ledger_entries} and rules out the classic "double negative" bug
 * where a negative amount plus a flipped direction silently cancel out).
 */
public record Entry(UUID accountId, Direction direction, long amount) {

    public Entry {
        if (amount <= 0) {
            throw new IllegalArgumentException("Entry amount must be > 0, got: " + amount);
        }
    }

    public static Entry debit(UUID accountId, long amount) {
        return new Entry(accountId, Direction.DEBIT, amount);
    }

    public static Entry credit(UUID accountId, long amount) {
        return new Entry(accountId, Direction.CREDIT, amount);
    }
}
