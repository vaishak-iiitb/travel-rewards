package com.travelrewards.payment.api;

import com.travelrewards.commons.error.ValidationException;
import com.travelrewards.commons.idempotency.IdempotentExecutor;
import com.travelrewards.payment.chaos.ChaosEngine;
import com.travelrewards.payment.domain.Payment;
import com.travelrewards.payment.domain.PaymentService;
import com.travelrewards.payment.domain.PaymentService.AuthorizeCommand;
import com.travelrewards.payment.domain.PaymentService.VoidResult;
import com.travelrewards.payment.domain.PaymentStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A simulated card gateway (ADR-19): authorize places a hold, capture takes the money, void
 * releases an uncaptured hold, refund returns captured money. All simulated: no card network.
 *
 * <p>Every POST needs an Idempotency-Key and goes through the chaos engine:
 * latency, then maybe a 503 before any effect, then the operation (idempotent), then maybe a
 * held response after the effect committed (the ambiguous-timeout case).
 */
@RestController
@RequestMapping("/payments")
public class PaymentController {

    static final String SCOPE = "merchant";
    static final String REF_PATTERN = "[A-Za-z0-9._:-]+";

    public record AuthorizeRequest(
            @NotBlank @Size(max = 100) @Pattern(regexp = REF_PATTERN) String merchantRef,
            @NotNull @Positive @Max(1_000_000_000L) Long amountPaise,
            @NotBlank @Pattern(regexp = "[A-Z]{3}") String currency,
            @NotBlank @Size(max = 64) String cardToken) {}

    public record VoidByReferenceRequest(@NotBlank @Size(max = 100) @Pattern(regexp = REF_PATTERN) String merchantRef) {}

    public record PaymentView(UUID paymentId, String merchantRef, String status, long amountPaise, String currency,
                              String declineCode, Instant authorizedAt, Instant authExpiresAt, Instant capturedAt,
                              Instant voidedAt, Instant refundedAt) {
        static PaymentView of(Payment p) {
            return new PaymentView(p.id(), p.merchantRef(), p.status().name(), p.amountPaise(), p.currency(),
                    p.declineCode(), p.authorizedAt(), p.authExpiresAt(), p.capturedAt(), p.voidedAt(), p.refundedAt());
        }
    }

    /** {@code payment} is absent when there was nothing to void. */
    public record VoidView(String outcome, PaymentView payment) {
        static VoidView of(VoidResult r) {
            return new VoidView(r.outcome().name(), r.payment() == null ? null : PaymentView.of(r.payment()));
        }
    }

    private final PaymentService payments;
    private final IdempotentExecutor idempotent;
    private final ChaosEngine chaos;

    public PaymentController(PaymentService payments, IdempotentExecutor idempotent, ChaosEngine chaos) {
        this.payments = payments;
        this.idempotent = idempotent;
        this.chaos = chaos;
    }

    /** 201 AUTHORIZED, or 402 with status DECLINED and a decline_code (stored and replayed like a success). */
    @PostMapping("/authorizations")
    public ResponseEntity<String> authorize(@RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
                                            @Valid @RequestBody AuthorizeRequest req) {
        checkCardToken(req.cardToken());
        return chaotic(roll -> idempotent.execute(SCOPE, key, Map.of("op", "authorize", "body", req), () -> {
            Payment p = payments.authorize(
                    new AuthorizeCommand(req.merchantRef(), req.amountPaise(), req.currency(), req.cardToken()), roll.decline());
            return ResponseEntity.status(p.status() == PaymentStatus.DECLINED ? 402 : 201).body(PaymentView.of(p));
        }));
    }

    @PostMapping("/{id}/capture")
    public ResponseEntity<String> capture(@RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
                                          @PathVariable UUID id) {
        return chaotic(roll -> idempotent.execute(SCOPE, key, Map.of("op", "capture", "id", id),
                () -> ResponseEntity.ok(PaymentView.of(payments.capture(id)))));
    }

    /** 200 even for an unknown id (outcome NOTHING_TO_VOID): compensation must be able to succeed. */
    @PostMapping("/{id}/void")
    public ResponseEntity<String> voidPayment(@RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
                                              @PathVariable UUID id) {
        return chaotic(roll -> idempotent.execute(SCOPE, key, Map.of("op", "void", "id", id),
                () -> ResponseEntity.ok(VoidView.of(payments.voidPayment(id)))));
    }

    @PostMapping("/void-by-reference")
    public ResponseEntity<String> voidByReference(@RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
                                                  @Valid @RequestBody VoidByReferenceRequest req) {
        return chaotic(roll -> idempotent.execute(SCOPE, key, Map.of("op", "void-by-reference", "body", req),
                () -> ResponseEntity.ok(VoidView.of(payments.voidByReference(req.merchantRef())))));
    }

    @PostMapping("/{id}/refund")
    public ResponseEntity<String> refund(@RequestHeader(name = IdempotentExecutor.HEADER, required = false) String key,
                                         @PathVariable UUID id) {
        return chaotic(roll -> idempotent.execute(SCOPE, key, Map.of("op", "refund", "id", id),
                () -> ResponseEntity.ok(PaymentView.of(payments.refund(id)))));
    }

    @GetMapping("/{id}")
    public PaymentView get(@PathVariable UUID id) {
        return PaymentView.of(payments.get(id));
    }

    /** Lookup by the merchant's order id (for reconciliation); 404 when no payment was ever created for it. */
    @GetMapping("/by-reference/{merchantRef}")
    public PaymentView getByReference(@PathVariable String merchantRef) {
        return PaymentView.of(payments.getByReference(merchantRef));
    }

    private ResponseEntity<String> chaotic(Function<ChaosEngine.Roll, ResponseEntity<String>> call) {
        ChaosEngine.Roll roll = chaos.roll();
        chaos.addLatency();
        if (roll.fail()) {
            return ResponseEntity.status(503).contentType(MediaType.APPLICATION_PROBLEM_JSON).body("""
                    {"type":"about:blank","title":"Service Unavailable","status":503,\
                    "detail":"Simulated gateway outage (chaos). Nothing was done; retry with the same Idempotency-Key.",\
                    "error_code":"GATEWAY_UNAVAILABLE"}""");
        }
        ResponseEntity<String> response = call.apply(roll);
        if (roll.dropResponse()) {
            chaos.holdResponse(); // the effect is committed; the caller's read timeout fires first
        }
        return response;
    }

    /** This gateway takes tokens only. A card number is refused outright, and never logged or stored. */
    static void checkCardToken(String token) {
        String digits = token.replaceAll("[ -]", "");
        if (digits.matches("\\d{12,19}")) {
            throw new ValidationException("PAN_NOT_ACCEPTED",
                    "Send a card token (tok_...), never a card number: this simulator is not PCI-DSS scoped");
        }
        if (!token.matches("tok_[A-Za-z0-9_]{1,60}")) {
            throw new ValidationException("INVALID_CARD_TOKEN", "card_token must look like tok_<letters, digits, _>");
        }
    }
}
