# ADR-05 Money and coins: integer minor units

**Decision:**
- **Money:** money is `long` paise everywhere: Java, JSON (`*_paise`) and `BIGINT` columns. `Money(long minor, String currency)` (platform-commons) refuses arithmetic across currencies and uses `Math.multiplyExact`, so overflow throws instead of wrapping.
- **Coins:** coins are whole `long` counts, and 1 coin redeems for Rs 1 = 100 paise. Coins are a separate liability unit on the ledger (ADR-06), not money.
- **Rates:** rates are basis points (500 bps = 5%). Coins earned = `floor(amountPaise * bps / 1_000_000)`. The rounding policy is **floor**: the system never over-credits.
- **No floating point:** there is no `double`, `float` or `BigDecimal` in any persisted path.

**Chosen over:**
- `BigDecimal` / `NUMERIC(19,4)`: exact, but slower and verbose, and `equals` vs `compareTo` and scale bugs are easy to write.
- `double`: wrong (0.1 + 0.2 != 0.3).

**When the alternative wins:** multi-currency systems with sub-minor-unit precision (FX rates, interest accrual, crypto), where `BigDecimal` with explicit scale and rounding, or a decimal type, is necessary. Currencies with a different exponent (JPY 0, KWD 3) need the exponent carried with the amount.

See docs/notes/money-and-time.md.
