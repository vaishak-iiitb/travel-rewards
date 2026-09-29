package com.travelrewards.commons.money;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MoneyTest {

    @Test
    void plusAddsMinorUnits() {
        Money a = Money.of(10_000, "INR");
        Money b = Money.of(2_500, "INR");
        assertThat(a.plus(b)).isEqualTo(Money.of(12_500, "INR"));
    }

    @Test
    void minusSubtractsMinorUnits() {
        Money a = Money.of(10_000, "INR");
        Money b = Money.of(2_500, "INR");
        assertThat(a.minus(b)).isEqualTo(Money.of(7_500, "INR"));
    }

    @Test
    void plusRejectsCurrencyMismatch() {
        Money inr = Money.of(100, "INR");
        Money usd = Money.of(100, "USD");
        assertThatThrownBy(() -> inr.plus(usd)).isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void minusRejectsCurrencyMismatch() {
        Money inr = Money.of(100, "INR");
        Money usd = Money.of(100, "USD");
        assertThatThrownBy(() -> inr.minus(usd)).isInstanceOf(CurrencyMismatchException.class);
    }

    @Test
    void plusOverflowThrowsInsteadOfWrapping() {
        Money a = Money.of(Long.MAX_VALUE, "INR");
        Money b = Money.of(1, "INR");
        assertThatThrownBy(() -> a.plus(b)).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void constructorRejectsBadCurrencyCode() {
        assertThatThrownBy(() -> Money.of(100, "RUPEE")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @CsvSource({
        // amountPaise, bps, expectedCoins   (coins = floor(amount * bps / 1_000_000)... here percentBps
        //  divides by 10_000 per the "bps -> fraction" step; the *rupee* conversion is a caller concern)
        "10000, 500, 500",   // Rs 100 at 5% (500 bps) -> 5.00 in minor units of the *bps application*, floors exactly
        "10001, 500, 500",   // one paise over -> still floors down, never rounds up
        "99, 500, 4",        // small amount, confirms floor not round
        "0, 500, 0",
        "10000, 0, 0"
    })
    void percentBpsFloors(long amountPaise, int bps, long expectedResult) {
        Money m = Money.of(amountPaise, "INR");
        assertThat(m.percentBps(bps)).isEqualTo(expectedResult);
    }

    @Test
    void percentBpsRejectsNegativeRate() {
        Money m = Money.of(1000, "INR");
        assertThatThrownBy(() -> m.percentBps(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void percentBpsOverflowThrows() {
        Money m = Money.of(Long.MAX_VALUE / 2, "INR");
        assertThatThrownBy(() -> m.percentBps(10_000)).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void isPositiveAndIsNegative() {
        assertThat(Money.of(1, "INR").isPositive()).isTrue();
        assertThat(Money.of(-1, "INR").isNegative()).isTrue();
        assertThat(Money.zero("INR").isPositive()).isFalse();
        assertThat(Money.zero("INR").isNegative()).isFalse();
    }

    @Test
    void equalsIsValueBased() {
        assertThat(Money.of(500, "INR")).isEqualTo(Money.of(500, "INR"));
        assertThat(Money.of(500, "INR")).isNotEqualTo(Money.of(500, "USD"));
    }
}
