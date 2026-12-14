package com.travelrewards.booking.bookings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.booking.saga.SagaKickoff;
import com.travelrewards.booking.saga.SagaRepository;
import org.springframework.beans.factory.annotation.Value;
import com.travelrewards.booking.rewards.RewardsWalletClient;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.idempotency.IdempotentExecutor;
import com.travelrewards.commons.security.CurrentUser;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Bookings for the signed-in user. The user id always comes from the token, never from the request,
 * so a booking is visible only to its owner (another user's id is a 404, not a 403).
 */
@RestController
public class BookingController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(BookingController.class);

    private final BookingService bookings;
    private final IdempotentExecutor idempotent;
    private final RewardsWalletClient wallet;
    private final ObjectMapper mapper;
    private final SagaRepository sagas;
    private final SagaKickoff kickoff;
    private final boolean kickoffEnabled;
    private final Optional<VelocityRules> velocity;
    private final BookingCancellation cancellation;

    public BookingController(BookingService bookings, IdempotentExecutor idempotent, RewardsWalletClient wallet,
                             ObjectMapper mapper, SagaRepository sagas, SagaKickoff kickoff,
                             @Value("${booking.saga.kickoff-enabled:true}") boolean kickoffEnabled,
                             Optional<VelocityRules> velocity, BookingCancellation cancellation) {
        this.bookings = bookings;
        this.idempotent = idempotent;
        this.wallet = wallet;
        this.mapper = mapper;
        this.sagas = sagas;
        this.kickoff = kickoff;
        this.kickoffEnabled = kickoffEnabled;
        this.velocity = velocity;
        this.cancellation = cancellation;
    }

    /**
     * 202 Accepted: the booking is recorded (PENDING) and the saga takes it from here; poll GET
     * /api/bookings/{id}. A retry with the same Idempotency-Key replays this exact response.
     */
    @PostMapping("/api/bookings")
    public ResponseEntity<String> create(@RequestHeader(value = IdempotentExecutor.HEADER, required = false) String key,
                                         @Valid @RequestBody CreateBookingRequest req,
                                         @AuthenticationPrincipal Jwt jwt) throws Exception {
        UUID userId = CurrentUser.id();
        String scope = "user:" + userId;
        if (!idempotent.isCompleted(scope, key)) {
            // Fail fast, outside the transaction (a replay skips this, so it returns the original 202).
            BookingService.Quote quote = bookings.quote(req);
            if (quote.coins() > 0) {
                OptionalLong available = wallet.availableCoins(jwt.getTokenValue());
                if (available.isPresent() && available.getAsLong() < quote.coins()) {
                    throw new ConflictException("INSUFFICIENT_COINS", "You have " + available.getAsLong()
                            + " coins available; this booking asks for " + quote.coins());
                }
            }
            // Last of the fail-fast checks, so a request that fails the cheap ones never uses up the window (S27).
            velocity.ifPresent(v -> v.check(userId, key, req.cardToken(), quote.cashPaise()));
        }
        ResponseEntity<String> response = idempotent.execute(scope, key, Map.of("op", "create-booking", "body", req), () -> {
            BookingService.Quote quote = bookings.quote(req);
            return ResponseEntity.accepted().body(bookings.create(userId, key, req, quote));
        });
        String id = mapper.readTree(response.getBody()).path("id").asText();
        // Ids and amounts only: never passenger names, dates of birth or card tokens (ADR-24).
        log.info("booking accepted id={} fare={} passengers={} coins={} replayed={}", id, req.fareBucketId(),
                req.passengers().size(), req.coinsToUse(), response.getHeaders().getFirst("Idempotent-Replayed"));
        if (kickoffEnabled && response.getStatusCode().value() == 202) {
            // After the commit. On a replay the saga is usually already running or done: the claim makes this a no-op.
            sagas.findIdByBooking(UUID.fromString(id)).ifPresent(kickoff::start);
        }
        return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                .header(HttpHeaders.LOCATION, URI.create("/api/bookings/" + id).toString())
                .body(response.getBody());
    }

    /**
     * 202 Accepted (S27): the booking is CANCELLING and its cancellation saga refunds the payment and
     * the coins, then puts the seats back; poll GET /api/bookings/{id} until CANCELLED. Idempotent by
     * state: repeating it returns the current state. 409 BOOKING_NOT_CANCELLABLE (not CONFIRMED),
     * 409 BOOKING_DEPARTED.
     */
    @PostMapping("/api/bookings/{id}/cancel")
    public ResponseEntity<BookingView> cancel(@PathVariable UUID id) {
        UUID userId = CurrentUser.id();
        BookingCancellation.Result r = cancellation.cancel(id, userId);
        log.info("booking cancel id={} started={}", id, r.started());
        if (kickoffEnabled && r.started()) {
            kickoff.start(r.sagaId());
        }
        return ResponseEntity.accepted().body(bookings.get(id, userId));
    }

    @GetMapping("/api/bookings/{id}")
    public BookingView get(@PathVariable UUID id) {
        return bookings.get(id, CurrentUser.id());
    }

    @GetMapping("/api/bookings")
    public BookingView.Page<BookingView.Summary> list(@RequestParam(required = false) String cursor,
                                                     @RequestParam(defaultValue = "20") int limit) {
        return bookings.list(CurrentUser.id(), cursor, limit);
    }
}
