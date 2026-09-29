package com.travelrewards.commons.error;

/** The request itself is invalid (bad input), independent of current state. Maps to 422. */
public class ValidationException extends DomainException {
    public ValidationException(String errorCode, String message) {
        super(errorCode, message);
    }
}
