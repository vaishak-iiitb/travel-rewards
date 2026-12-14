package com.travelrewards.booking.bookings;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * POST /api/bookings. The fare bucket fixes flight, cabin and price; the passenger list fixes the
 * seat count. {@code coins_to_use} is how many coins (1 coin = 100 paise) pay part of the total;
 * the rest is cash charged to {@code card_token} (a simulated token, never a card number).
 */
public record CreateBookingRequest(
        @NotNull UUID fareBucketId,
        @NotNull @Size(min = 1, max = 9) List<@Valid @NotNull PassengerInput> passengers,
        @PositiveOrZero @Max(100_000_000) Long coinsToUse,
        @Size(max = 64) String cardToken) {

    public long coins() {
        return coinsToUse == null ? 0 : coinsToUse;
    }

    /** Redacted (ADR-24): a stray {@code log.info("{}", request)} must not leak names, birth dates or the card token. */
    @Override
    public String toString() {
        return "CreateBookingRequest[fareBucketId=" + fareBucketId + ", passengers=" + (passengers == null ? 0 : passengers.size())
                + ", coinsToUse=" + coinsToUse + ", cardToken=" + (cardToken == null ? "null" : "<redacted>") + "]";
    }

    public record PassengerInput(
            @NotBlank @Size(max = 50) @Pattern(regexp = NAME) String firstName,
            @NotBlank @Size(max = 50) @Pattern(regexp = NAME) String lastName,
            @NotNull @Past LocalDate dob,
            @NotNull @Pattern(regexp = "M|F|X") String gender) {

        @Override
        public String toString() {
            return "PassengerInput[<redacted>]";
        }
    }

    /** Letters (any script), spaces, apostrophes, hyphens and dots. */
    static final String NAME = "[\\p{L}][\\p{L} .'-]*";
}
