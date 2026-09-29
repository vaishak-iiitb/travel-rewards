package com.travelrewards.commons.money;

/** Thrown when arithmetic is attempted between two {@link Money} values of different currencies. */
public class CurrencyMismatchException extends RuntimeException {
    public CurrencyMismatchException(String left, String right) {
        super("Currency mismatch: %s vs %s".formatted(left, right));
    }
}
