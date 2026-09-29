package com.travelrewards.commons.error;

/** The request conflicts with current state (e.g. idempotency key reused with a different payload, duplicate booking). */
public class ConflictException extends DomainException {
    public ConflictException(String errorCode, String message) {
        super(errorCode, message);
    }
}
