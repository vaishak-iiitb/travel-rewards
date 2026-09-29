package com.travelrewards.commons.error;

/**
 * Base class for exceptions that represent a business rule violation (as
 * opposed to a programming bug or infrastructure failure). Each subclass maps
 * to a specific HTTP status in {@link GlobalExceptionHandler}, so domain code
 * throws the *meaning* (not found, conflict, invalid) and never touches HTTP
 * status codes directly - keeps the domain layer framework-free per ADR-28's
 * "domain code is never shared/coupled to infrastructure" stance.
 */
public abstract class DomainException extends RuntimeException {

    private final String errorCode;

    protected DomainException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    protected DomainException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    /** Short, stable machine-readable code (e.g. "WALLET_INSUFFICIENT_BALANCE"), independent of the message text. */
    public String errorCode() {
        return errorCode;
    }
}
