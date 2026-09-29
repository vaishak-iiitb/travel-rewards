package com.travelrewards.commons.money;

import java.util.Objects;

/**
 * Exact money as a long count of minor units (paise for INR) plus an ISO-4217
 * currency code. No {@code double}, no {@code BigDecimal} on persisted paths.
 *
 * <p>Why: {@code 0.1 + 0.2 != 0.3} in binary floating point, which is an
 * instant correctness bug in a ledger. {@code BigDecimal} is exact but slower,
 * more verbose, and has the classic {@code equals} vs {@code compareTo} trap
 * (scale is part of {@code equals}). A {@code long} of minor units is exact,
 * fast, trivially indexable, and forces explicit rounding decisions instead of
 * hiding them - see ADR-05.
 *
 * <p>All arithmetic uses {@link Math#addExact}/{@link Math#subtractExact}/
 * {@link Math#multiplyExact} so overflow throws {@link ArithmeticException}
 * immediately instead of silently wrapping.
 */
public record Money(long minor, String currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (currency.length() != 3) {
            throw new IllegalArgumentException("currency must be an ISO-4217 3-letter code, got: " + currency);
        }
    }

    public static Money of(long minor, String currency) {
        return new Money(minor, currency);
    }

    public static Money zero(String currency) {
        return new Money(0L, currency);
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(this.minor, other.minor), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(this.minor, other.minor), currency);
    }

    public boolean isNegative() {
        return minor < 0;
    }

    public boolean isPositive() {
        return minor > 0;
    }

    /**
     * Applies a basis-point rate (500 bps = 5%) and floors the result. Floor
     * (never round up) is the chosen rounding policy for reward earning - the
     * platform must never over-credit coins; see ADR-05, ADR-09.
     *
     * <p>bps -> fraction is divide by 10,000 (1 bp = 0.01% = 1/10,000).
     */
    public long percentBps(int bps) {
        if (bps < 0) {
            throw new IllegalArgumentException("bps must be >= 0, got: " + bps);
        }
        long scaled = Math.multiplyExact(this.minor, (long) bps);
        return Math.floorDiv(scaled, 10_000L);
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (!this.currency.equals(other.currency)) {
            throw new CurrencyMismatchException(this.currency, other.currency);
        }
    }
}
