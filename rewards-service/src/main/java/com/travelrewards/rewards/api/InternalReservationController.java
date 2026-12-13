package com.travelrewards.rewards.api;

import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.idempotency.IdempotentExecutor;
import com.travelrewards.rewards.wallet.CoinReservation;
import com.travelrewards.rewards.wallet.CoinReservationRepository;
import com.travelrewards.rewards.wallet.ReservationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * TCC coin reservations for the booking saga (FR-R5). Service tokens only (the /internal/** filter
 * chain). Every POST takes an {@code Idempotency-Key}: the effect and the stored response commit in
 * one transaction, so a retried call after a timeout replays the first answer instead of acting twice.
 * booking_ref is a second, natural key: one reservation per booking whatever key is sent.
 */
@RestController
@RequestMapping("/internal/reservations")
@Tag(name = "Internal: reservations", description = "Reserve / commit / release coins for the booking saga")
@SecurityRequirement(name = "service-jwt")
public class InternalReservationController {

    public static final int DEFAULT_TTL_SECONDS = 900;

    public record ReserveRequest(
            @NotNull UUID userId,
            @NotNull @Positive @Max(100_000_000) Long amount,
            @NotBlank @Size(max = 100) @Pattern(regexp = "[A-Za-z0-9._:-]+") String bookingRef,
            @Min(30) @Max(3600) Integer ttlSeconds) {}

    public record ReservationView(UUID reservationId, UUID userId, String bookingRef, long amount, String status,
                                  Instant expiresAt) {
        static ReservationView of(CoinReservation r) {
            return new ReservationView(r.id(), r.userId(), r.bookingRef(), r.amount(), r.status().name(), r.expiresAt());
        }
    }

    private final ReservationService reservations;
    private final CoinReservationRepository reservationRepository;
    private final RewardsReadRepository reads;
    private final IdempotentExecutor idempotent;
    private final Clock clock;

    public InternalReservationController(ReservationService reservations, CoinReservationRepository reservationRepository,
                                         RewardsReadRepository reads, IdempotentExecutor idempotent, Clock clock) {
        this.reservations = reservations;
        this.reservationRepository = reservationRepository;
        this.reads = reads;
        this.idempotent = idempotent;
        this.clock = clock;
    }

    @PostMapping
    @Operation(summary = "Reserve coins", description = "201 with the reservation. 409 INSUFFICIENT_BALANCE, "
            + "409 BOOKING_REF_CONFLICT (booking_ref already used for a different user or amount), 404 user unknown.")
    public ResponseEntity<String> reserve(
            @Parameter(required = true) @RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
            @Valid @RequestBody ReserveRequest request,
            @AuthenticationPrincipal Jwt caller) {
        return idempotent.execute(scope(caller), key, Map.of("op", "reserve", "body", request), () -> {
            if (!reads.userExists(request.userId())) {
                throw NotFoundException.of("user", request.userId());
            }
            int ttl = request.ttlSeconds() == null ? DEFAULT_TTL_SECONDS : request.ttlSeconds();
            CoinReservation r = reservations.reserve(request.userId(), request.amount(), request.bookingRef(),
                    clock.instant().plusSeconds(ttl));
            if (!r.userId().equals(request.userId()) || r.amount() != request.amount()) {
                throw new ConflictException("BOOKING_REF_CONFLICT",
                        "booking_ref " + request.bookingRef() + " already has a reservation with different details");
            }
            return ResponseEntity.status(201).body(ReservationView.of(r));
        });
    }

    @PostMapping("/{id}/commit")
    @Operation(summary = "Commit a reservation (coins are spent)", description = "Idempotent: committing a COMMITTED "
            + "reservation returns it unchanged. 409 RESERVATION_NOT_COMMITTABLE (released/expired) or RESERVATION_EXPIRED.")
    public ResponseEntity<String> commit(
            @Parameter(required = true) @RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
            @PathVariable UUID id, @AuthenticationPrincipal Jwt caller) {
        return idempotent.execute(scope(caller), key, Map.of("op", "commit", "id", id), () -> {
            existing(id);
            reservations.commit(id);
            return ResponseEntity.ok(ReservationView.of(reservations.find(id)));
        });
    }

    @PostMapping("/{id}/release")
    @Operation(summary = "Release a reservation (coins go back)", description = "Idempotent: releasing a RELEASED "
            + "or EXPIRED reservation returns it unchanged. 409 RESERVATION_NOT_RELEASABLE once committed.")
    public ResponseEntity<String> release(
            @Parameter(required = true) @RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
            @PathVariable UUID id, @AuthenticationPrincipal Jwt caller) {
        return idempotent.execute(scope(caller), key, Map.of("op", "release", "id", id), () -> {
            existing(id);
            reservations.release(id);
            return ResponseEntity.ok(ReservationView.of(reservations.find(id)));
        });
    }

    public record ReleaseByRefRequest(@NotBlank @Size(max = 100) @Pattern(regexp = "[A-Za-z0-9._:-]+") String bookingRef) {}

    public record ReleaseByRefView(String bookingRef, String outcome, ReservationView reservation) {}

    @PostMapping("/release-by-booking-ref")
    @Operation(summary = "Release whatever is reserved for a booking_ref (saga compensation)", description = "For a caller "
            + "that never learned the reservation id. outcome: RELEASED, ALREADY_RELEASED (released or expired), or "
            + "NOTHING_TO_RELEASE (a tombstone then refuses a later reserve with 409 BOOKING_REF_RELEASED). "
            + "409 RESERVATION_NOT_RELEASABLE if it was committed.")
    public ResponseEntity<String> releaseByBookingRef(
            @Parameter(required = true) @RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
            @Valid @RequestBody ReleaseByRefRequest request, @AuthenticationPrincipal Jwt caller) {
        return idempotent.execute(scope(caller), key, Map.of("op", "release-by-ref", "body", request), () -> {
            ReservationService.ReleaseByRefResult r = reservations.releaseByBookingRef(request.bookingRef());
            return ResponseEntity.ok(new ReleaseByRefView(request.bookingRef(), r.outcome().name(),
                    r.reservation().map(ReservationView::of).orElse(null)));
        });
    }

    public record RefundByRefView(String bookingRef, String outcome, ReservationView reservation) {}

    @PostMapping("/refund-by-booking-ref")
    @Operation(summary = "Give back the coins of a committed reservation (booking cancelled)", description = "outcome: "
            + "REFUNDED or ALREADY_REFUNDED. 404 RESERVATION_NOT_FOUND; 409 RESERVATION_NOT_REFUNDABLE unless it was committed.")
    public ResponseEntity<String> refundByBookingRef(
            @Parameter(required = true) @RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
            @Valid @RequestBody ReleaseByRefRequest request, @AuthenticationPrincipal Jwt caller) {
        return idempotent.execute(scope(caller), key, Map.of("op", "refund-by-ref", "body", request), () -> {
            ReservationService.RefundResult r = reservations.refundByBookingRef(request.bookingRef());
            return ResponseEntity.ok(new RefundByRefView(request.bookingRef(), r.outcome().name(), ReservationView.of(r.reservation())));
        });
    }

    @GetMapping("/{id}")
    @Operation(summary = "Read a reservation", description = "Lets the saga find out what happened after a timeout.")
    public ReservationView get(@PathVariable UUID id) {
        return ReservationView.of(existing(id));
    }

    private CoinReservation existing(UUID id) {
        return reservationRepository.findOptional(id).orElseThrow(() -> NotFoundException.of("reservation", id));
    }

    /** Keys belong to the calling service: two services can never collide on a key. */
    private static String scope(Jwt caller) {
        return "svc:" + caller.getSubject();
    }
}
