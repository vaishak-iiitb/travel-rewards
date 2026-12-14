package com.travelrewards.payment.domain;

import java.time.Instant;
import java.util.UUID;

public record Payment(
        UUID id,
        String merchantRef,
        long amountPaise,
        String currency,
        String cardToken,
        PaymentStatus status,
        String declineCode,
        Instant authorizedAt,
        Instant authExpiresAt,
        Instant capturedAt,
        Instant voidedAt,
        Instant refundedAt) {}
