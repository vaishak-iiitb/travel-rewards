package com.travelrewards.booking.bookings;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.error.BadRequestException;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.error.ValidationException;
import com.travelrewards.commons.id.Ids;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Accepts a booking: validates it against the fare, splits the price into coins and cash, and writes
 * the booking, its passengers and the saga's first row. It runs inside IdempotentExecutor's
 * transaction (local DB only), so for one Idempotency-Key all of it commits once or not at all.
 * Seats, coins and payment are the saga's job (S19-S21): this only records the intent (202).
 */
public class BookingService {

    /** The saga's first state (S19 defines the rest). */
    public static final String SAGA_START = "STARTED";
    public static final long PAISE_PER_COIN = 100;

    private final BookingRepository bookings;
    private final ObjectMapper mapper;
    private final Clock clock;

    public BookingService(BookingRepository bookings, ObjectMapper mapper, Clock clock) {
        this.bookings = bookings;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** Price and coin/cash split, checked before anything is written (and before the coin pre-check). */
    public record Quote(BookingRepository.Fare fare, int passengers, long totalPaise, long coins, long cashPaise) {}

    public Quote quote(CreateBookingRequest req) {
        BookingRepository.Fare fare = bookings.findFare(req.fareBucketId())
                .orElseThrow(() -> new NotFoundException("FARE_NOT_FOUND", "No fare bucket " + req.fareBucketId()));
        Instant now = clock.instant();
        if (!fare.departureAt().isAfter(now)) {
            throw new ValidationException("FLIGHT_DEPARTED", "Flight " + fare.flightNo() + " has already departed");
        }
        int pax = req.passengers().size();
        if (fare.seatsAvailable() < pax) {
            // advisory: the saga's hold is the real check (a seat can go between now and then)
            throw new ConflictException("SOLD_OUT", "Only " + fare.seatsAvailable() + " seats left in this fare");
        }
        long total = Math.multiplyExact(fare.pricePaise(), pax);
        long coins = req.coins();
        if (coins > total / PAISE_PER_COIN) {
            throw new ValidationException("COINS_EXCEED_FARE",
                    "At most " + total / PAISE_PER_COIN + " coins can pay for a total of " + total + " paise");
        }
        long cash = total - coins * PAISE_PER_COIN;
        if (cash > 0) {
            checkCardToken(req.cardToken());
        }
        return new Quote(fare, pax, total, coins, cash);
    }

    /** Writes booking + passengers + saga row. Must run inside the caller's (executor's) transaction. */
    public BookingView create(UUID userId, String idempotencyKey, CreateBookingRequest req, Quote q) {
        Instant now = clock.instant();
        UUID bookingId = Ids.newId(clock);
        try {
            bookings.insertBooking(new BookingRepository.NewBooking(bookingId, userId, req.fareBucketId(), q.passengers(),
                    q.totalPaise(), q.coins(), q.cashPaise(), idempotencyKey, now));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // The key's idempotency row was purged (retention, ADR-20) but its booking remains: never a
            // second booking, and a clear answer instead of a 500.
            throw new ConflictException("IDEMPOTENCY_KEY_EXPIRED",
                    "This Idempotency-Key was already used for a booking whose stored response has expired; use a new key");
        }
        for (int i = 0; i < req.passengers().size(); i++) {
            bookings.insertPassenger(Ids.newId(clock), bookingId, i + 1, req.passengers().get(i));
        }
        bookings.insertSaga(Ids.newId(clock), bookingId, SAGA_START, sagaContext(userId, req, q), now);
        return bookings.find(bookingId, userId).orElseThrow();
    }

    public BookingView get(UUID bookingId, UUID userId) {
        return bookings.find(bookingId, userId).orElseThrow(() -> new NotFoundException("BOOKING_NOT_FOUND", "No booking " + bookingId));
    }

    public BookingView.Page<BookingView.Summary> list(UUID userId, String cursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw new BadRequestException("INVALID_LIMIT", "limit must be 1-100");
        }
        BookingCursor.Key after = cursor == null || cursor.isBlank() ? null : BookingCursor.parse(cursor);
        var rows = bookings.page(userId, after, limit + 1);
        if (rows.size() <= limit) {
            return new BookingView.Page<>(rows, null);
        }
        var page = rows.subList(0, limit);
        var last = page.getLast();
        return new BookingView.Page<>(page, BookingCursor.of(last.createdAt(), last.id()));
    }

    /** What the saga needs to run without re-reading the request. card_token is a simulated token. */
    private String sagaContext(UUID userId, CreateBookingRequest req, Quote q) {
        Map<String, Object> ctx = new LinkedHashMap<>();
        ctx.put("user_id", userId);
        ctx.put("fare_bucket_id", req.fareBucketId());
        ctx.put("quantity", q.passengers());
        ctx.put("total_paise", q.totalPaise());
        ctx.put("coins", q.coins());
        ctx.put("cash_paise", q.cashPaise());
        if (q.cashPaise() > 0) {
            ctx.put("card_token", req.cardToken());
        }
        try {
            return mapper.writeValueAsString(ctx);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Same rules as the payment simulator, checked here so a bad token fails now, not mid-saga. */
    static void checkCardToken(String token) {
        if (token == null || token.isBlank()) {
            throw new ValidationException("CARD_TOKEN_REQUIRED", "card_token is required when part of the price is paid in cash");
        }
        if (token.replaceAll("[\\s-]", "").matches("\\d{12,19}")) {
            throw new ValidationException("PAN_NOT_ACCEPTED",
                    "Send a card token (tok_...), never a card number: this is a simulation, not PCI-DSS scoped");
        }
        if (!token.matches("tok_[A-Za-z0-9_]{1,60}")) {
            throw new ValidationException("INVALID_CARD_TOKEN", "card_token must look like tok_<letters, digits, _>");
        }
    }
}
