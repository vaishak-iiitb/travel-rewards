package com.travelrewards.payment.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.commons.outbox.OutboxRecord;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.payment.domain.PaymentTransitions.Decision;
import com.travelrewards.payment.domain.PaymentTransitions.Kind;
import com.travelrewards.payment.domain.PaymentTransitions.Operation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The simulated gateway's operations. Each runs in one transaction (joining the caller's, e.g.
 * the IdempotentExecutor's) and writes its webhook event to the outbox in that same transaction,
 * so a state change and its notification can never disagree.
 *
 * <p>Nothing here talks to a card network: authorizations are decided by the card token
 * ({@code tok_decline_<code>} always declines) or by the chaos engine's decline roll.
 */
public class PaymentService {

    public static final String WEBHOOK_TOPIC = "payment.webhooks";
    public static final String DECLINE_TOKEN_PREFIX = "tok_decline_";

    public record AuthorizeCommand(String merchantRef, long amountPaise, String currency, String cardToken) {}

    public enum VoidOutcome { VOIDED, ALREADY_VOIDED, NOTHING_TO_VOID }

    /** {@code payment} is null when the gateway has no payment for the id or reference. */
    public record VoidResult(VoidOutcome outcome, Payment payment) {}

    private final PaymentRepository payments;
    private final OutboxRepository outbox;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Duration authTtl;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public PaymentService(PaymentRepository payments, OutboxRepository outbox, ObjectMapper mapper, Clock clock,
                          Duration authTtl, DataSource dataSource) {
        this(payments, outbox, mapper, clock, authTtl, dataSource, new SimpleMeterRegistry());
    }

    /** @param meters counts committed operations as {@code payment.operations{type}} (S24), e.g. type=payment.declined */
    public PaymentService(PaymentRepository payments, OutboxRepository outbox, ObjectMapper mapper, Clock clock,
                          Duration authTtl, DataSource dataSource, MeterRegistry meters) {
        this.meters = meters;
        this.payments = payments;
        this.outbox = outbox;
        this.mapper = mapper;
        this.clock = clock;
        this.authTtl = authTtl;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * Places a hold, or declines. One payment per merchant_ref: a repeat with the same details
     * returns the existing payment (approved or declined, never re-rolled); different details are a
     * 409. A reference already voided by {@link #voidByReference} is refused, so a late
     * authorization can never outlive the order's compensation.
     */
    public Payment authorize(AuthorizeCommand cmd, boolean chaosDecline) {
        return tx.execute(status -> {
            payments.lockReference(cmd.merchantRef());
            if (payments.isReferenceVoided(cmd.merchantRef())) {
                throw new ConflictException("REFERENCE_VOIDED",
                        "merchant_ref " + cmd.merchantRef() + " was voided; it cannot be authorized");
            }
            var existing = payments.findByReferenceForUpdate(cmd.merchantRef());
            if (existing.isPresent()) {
                Payment p = existing.get();
                if (p.amountPaise() != cmd.amountPaise() || !p.currency().equals(cmd.currency())
                        || !p.cardToken().equals(cmd.cardToken())) {
                    throw new ConflictException("MERCHANT_REF_CONFLICT",
                            "merchant_ref " + cmd.merchantRef() + " already has a payment with different details");
                }
                return p;
            }
            String declineCode = declineCode(cmd.cardToken(), chaosDecline);
            Instant now = clock.instant();
            Payment p = declineCode == null
                    ? new Payment(Ids.newId(clock), cmd.merchantRef(), cmd.amountPaise(), cmd.currency(), cmd.cardToken(),
                            PaymentStatus.AUTHORIZED, null, now, now.plus(authTtl), null, null, null)
                    : new Payment(Ids.newId(clock), cmd.merchantRef(), cmd.amountPaise(), cmd.currency(), cmd.cardToken(),
                            PaymentStatus.DECLINED, declineCode, null, null, null, null, null);
            payments.insert(p, now);
            emit(declineCode == null ? "payment.authorized" : "payment.declined", p, now);
            return p;
        });
    }

    public Payment capture(UUID id) {
        return tx.execute(status -> {
            Payment p = payments.findForUpdate(id).orElseThrow(() -> NotFoundException.of("payment", id));
            Decision d = PaymentTransitions.decide(p.status(), Operation.CAPTURE);
            if (d.kind() == Kind.ILLEGAL) {
                throw new ConflictException("PAYMENT_NOT_CAPTURABLE", "Payment " + id + " is " + p.status() + ", cannot capture");
            }
            if (d.kind() == Kind.NOOP) {
                return p;
            }
            Instant now = clock.instant();
            if (!now.isBefore(p.authExpiresAt())) {
                throw new ConflictException("AUTHORIZATION_EXPIRED",
                        "Authorization " + id + " expired at " + p.authExpiresAt() + "; the hold has lapsed");
            }
            return apply(p, d, now, "payment.captured");
        });
    }

    /** Compensation-friendly: unknown id or a declined payment is success with NOTHING_TO_VOID. */
    public VoidResult voidPayment(UUID id) {
        return tx.execute(status -> payments.findForUpdate(id)
                .map(this::voidLocked)
                .orElse(new VoidResult(VoidOutcome.NOTHING_TO_VOID, null)));
    }

    /**
     * Void by the caller's order id, for when the caller never learned the payment id (its authorize
     * call timed out). If the gateway has no payment for the reference, a tombstone makes sure an
     * authorization still in flight is refused when it lands.
     */
    public VoidResult voidByReference(String merchantRef) {
        return tx.execute(status -> {
            payments.lockReference(merchantRef);
            var existing = payments.findByReferenceForUpdate(merchantRef);
            if (existing.isEmpty()) {
                payments.tombstoneReference(merchantRef, clock.instant());
                return new VoidResult(VoidOutcome.NOTHING_TO_VOID, null);
            }
            return voidLocked(existing.get());
        });
    }

    public Payment refund(UUID id) {
        return tx.execute(status -> {
            Payment p = payments.findForUpdate(id).orElseThrow(() -> NotFoundException.of("payment", id));
            Decision d = PaymentTransitions.decide(p.status(), Operation.REFUND);
            if (d.kind() == Kind.ILLEGAL) {
                throw new ConflictException("PAYMENT_NOT_REFUNDABLE", "Payment " + id + " is " + p.status()
                        + ", cannot refund" + (p.status() == PaymentStatus.AUTHORIZED ? " (void it instead)" : ""));
            }
            return d.kind() == Kind.NOOP ? p : apply(p, d, clock.instant(), "payment.refunded");
        });
    }

    public Payment get(UUID id) {
        return payments.find(id).orElseThrow(() -> NotFoundException.of("payment", id));
    }

    /** One payment per merchant_ref (UNIQUE), so this is 0 or 1. 404 PAYMENT_NOT_FOUND when there is none. */
    public Payment getByReference(String merchantRef) {
        return payments.findByReference(merchantRef).orElseThrow(() -> NotFoundException.of("payment", merchantRef));
    }

    private VoidResult voidLocked(Payment p) {
        Decision d = PaymentTransitions.decide(p.status(), Operation.VOID);
        return switch (d.kind()) {
            case ILLEGAL -> throw new ConflictException("PAYMENT_NOT_VOIDABLE",
                    "Payment " + p.id() + " is " + p.status() + ", cannot void (refund a captured payment)");
            case NOOP -> new VoidResult(p.status() == PaymentStatus.VOIDED ? VoidOutcome.ALREADY_VOIDED
                    : VoidOutcome.NOTHING_TO_VOID, p);
            case APPLY -> new VoidResult(VoidOutcome.VOIDED, apply(p, d, clock.instant(), "payment.voided"));
        };
    }

    private Payment apply(Payment p, Decision d, Instant now, String eventType) {
        payments.transition(p.id(), p.status(), d.next(), now);
        Payment updated = payments.find(p.id()).orElseThrow();
        emit(eventType, updated, now);
        return updated;
    }

    static String declineCode(String cardToken, boolean chaosDecline) {
        if (cardToken.startsWith(DECLINE_TOKEN_PREFIX) && cardToken.length() > DECLINE_TOKEN_PREFIX.length()) {
            return cardToken.substring(DECLINE_TOKEN_PREFIX.length());
        }
        return chaosDecline ? "generic_decline" : null;
    }

    private void emit(String type, Payment p, Instant at) {
        // Counted once the transaction commits: a rolled-back operation did not happen.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                meters.counter("payment.operations", "type", type).increment();
            }
        });
        UUID eventId = Ids.newId(clock);
        Map<String, Object> payment = new LinkedHashMap<>();
        payment.put("payment_id", p.id());
        payment.put("merchant_ref", p.merchantRef());
        payment.put("status", p.status().name());
        payment.put("amount_paise", p.amountPaise());
        payment.put("currency", p.currency());
        if (p.declineCode() != null) {
            payment.put("decline_code", p.declineCode());
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_id", eventId);
        event.put("type", type);
        event.put("occurred_at", at.toString());
        event.put("payment", payment);
        try {
            outbox.append(new OutboxRecord(eventId, WEBHOOK_TOPIC, "payment", p.id().toString(),
                    mapper.writeValueAsString(event)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
