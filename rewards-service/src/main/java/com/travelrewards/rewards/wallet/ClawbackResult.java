package com.travelrewards.rewards.wallet;

import java.util.UUID;

/**
 * Result of {@link ReservationService#clawback}. The chosen policy
 * (documented in docs/notes/reservations-tcc.md): claw back
 * {@code min(requested, available)} - the wallet never goes negative (the
 * schema enforces this with {@code CHECK (available >= 0)} regardless) -
 * and any amount that couldn't be recovered because the user already spent
 * those coins elsewhere is reported back as {@code shortfall}, not silently
 * dropped. The business absorbs a shortfall as a loss; it is logged for
 * visibility today and is a natural candidate for a proper metric/alert in
 * S24's observability work.
 */
public record ClawbackResult(UUID userId, long requested, long clawedBack, long shortfall) {

    public boolean hasShortfall() {
        return shortfall > 0;
    }
}
