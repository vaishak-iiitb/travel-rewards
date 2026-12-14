package com.travelrewards.booking.saga.steps;

import com.travelrewards.booking.clients.PaymentClient;
import com.travelrewards.booking.clients.RemoteResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The payment simulator as the saga sees it, in memory: one payment per merchant_ref, tok_decline_*
 * declines, capture only from AUTHORIZED (idempotent once CAPTURED), void by reference with tombstones.
 */
final class FakePayments implements PaymentClient {

    /** ref -> AUTHORIZED / DECLINED / CAPTURED / VOIDED / REFUNDED */
    final Map<String, String> payments = new ConcurrentHashMap<>();
    final Set<String> tombstones = ConcurrentHashMap.newKeySet();
    final List<String> calls = Collections.synchronizedList(new ArrayList<>());
    final AtomicInteger authorizeEffects = new AtomicInteger();
    final AtomicInteger captureEffects = new AtomicInteger();
    final AtomicInteger voidEffects = new AtomicInteger();
    final Deque<RemoteResult<Payment>> scriptAuthorize = new ArrayDeque<>();
    final Deque<RemoteResult<Payment>> scriptCapture = new ArrayDeque<>();

    static UUID idOf(String ref) {
        return UUID.nameUUIDFromBytes(ref.getBytes());
    }

    @Override
    public synchronized RemoteResult<Payment> authorize(String ref, long amount, String token, String key) {
        calls.add("authorize " + ref);
        if (!scriptAuthorize.isEmpty()) {
            return scriptAuthorize.poll();
        }
        if (tombstones.contains(ref)) {
            return new RemoteResult.Rejected<>(409, "REFERENCE_VOIDED", "voided");
        }
        if (token.startsWith("tok_decline_")) {
            payments.put(ref, "DECLINED");
            return new RemoteResult.Ok<>(new Payment(idOf(ref), "DECLINED", token.substring("tok_decline_".length())));
        }
        if (payments.putIfAbsent(ref, "AUTHORIZED") == null) {
            authorizeEffects.incrementAndGet();
        }
        return new RemoteResult.Ok<>(new Payment(idOf(ref), payments.get(ref), null));
    }

    @Override
    public synchronized RemoteResult<Payment> capture(UUID paymentId, String key) {
        String ref = payments.keySet().stream().filter(r -> idOf(r).equals(paymentId)).findFirst().orElse(null);
        calls.add("capture " + ref);
        if (!scriptCapture.isEmpty()) {
            return scriptCapture.poll();
        }
        if (ref == null) {
            return new RemoteResult.Rejected<>(404, "PAYMENT_NOT_FOUND", "unknown");
        }
        switch (payments.get(ref)) {
            case "AUTHORIZED" -> {
                payments.put(ref, "CAPTURED");
                captureEffects.incrementAndGet();
            }
            case "CAPTURED" -> { }
            default -> {
                return new RemoteResult.Rejected<>(409, "PAYMENT_NOT_CAPTURABLE", payments.get(ref));
            }
        }
        return new RemoteResult.Ok<>(new Payment(paymentId, "CAPTURED", null));
    }

    final AtomicInteger refundEffects = new AtomicInteger();

    @Override
    public synchronized RemoteResult<Payment> refund(UUID paymentId, String key) {
        String ref = payments.keySet().stream().filter(r -> idOf(r).equals(paymentId)).findFirst().orElse(null);
        calls.add("refund " + ref);
        if (ref == null) {
            return new RemoteResult.Rejected<>(404, "PAYMENT_NOT_FOUND", "unknown");
        }
        switch (payments.get(ref)) {
            case "CAPTURED" -> {
                payments.put(ref, "REFUNDED");
                refundEffects.incrementAndGet();
            }
            case "REFUNDED" -> { }
            default -> {
                return new RemoteResult.Rejected<>(409, "PAYMENT_NOT_REFUNDABLE", payments.get(ref));
            }
        }
        return new RemoteResult.Ok<>(new Payment(paymentId, "REFUNDED", null));
    }

    @Override
    public synchronized RemoteResult<Voided> voidByReference(String ref, String key) {
        calls.add("void " + ref);
        String state = payments.get(ref);
        if ("AUTHORIZED".equals(state)) {
            payments.put(ref, "VOIDED");
            voidEffects.incrementAndGet();
            return new RemoteResult.Ok<>(new Voided("VOIDED"));
        }
        if (state == null) {
            tombstones.add(ref);
        }
        return new RemoteResult.Ok<>(new Voided("VOIDED".equals(state) ? "ALREADY_VOIDED" : "NOTHING_TO_VOID"));
    }

    @Override
    public synchronized RemoteResult<java.util.Optional<Payment>> findByReference(String ref) {
        String state = payments.get(ref);
        return new RemoteResult.Ok<>(state == null ? java.util.Optional.empty() : java.util.Optional.of(new Payment(idOf(ref), state, null)));
    }
}
