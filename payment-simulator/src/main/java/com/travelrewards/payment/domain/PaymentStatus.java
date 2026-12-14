package com.travelrewards.payment.domain;

/** AUTHORIZED -> CAPTURED | VOIDED; CAPTURED -> REFUNDED. DECLINED is terminal from the start. */
public enum PaymentStatus { AUTHORIZED, CAPTURED, VOIDED, REFUNDED, DECLINED }
