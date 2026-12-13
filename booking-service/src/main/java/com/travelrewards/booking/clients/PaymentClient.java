package com.travelrewards.booking.clients;

import java.util.UUID;

/** Port to the payment simulator (authorize / capture / void-by-reference / refund). merchant_ref is the booking id. */
public interface PaymentClient {

    /** status AUTHORIZED, CAPTURED or DECLINED (with declineCode). */
    record Payment(UUID paymentId, String status, String declineCode) {}

    /** outcome: VOIDED, ALREADY_VOIDED or NOTHING_TO_VOID (all mean "no authorization left"). */
    record Voided(String outcome) {}

    /** A decline is {@link RemoteResult.Ok} with status DECLINED: a business answer, not a failure of the call. */
    RemoteResult<Payment> authorize(String merchantRef, long amountPaise, String cardToken, String idempotencyKey);

    RemoteResult<Payment> capture(UUID paymentId, String idempotencyKey);

    RemoteResult<Voided> voidByReference(String merchantRef, String idempotencyKey);

    /** S27 cancellation: full refund of a CAPTURED payment (status REFUNDED; a replay returns it unchanged). */
    RemoteResult<Payment> refund(UUID paymentId, String idempotencyKey);

    /** The payment for this merchant_ref (status AUTHORIZED, CAPTURED, VOIDED, REFUNDED or DECLINED), or empty if none exists. */
    RemoteResult<java.util.Optional<Payment>> findByReference(String merchantRef);
}
