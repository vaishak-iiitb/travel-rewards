package com.travelrewards.commons.error;

/** 401: the caller is not authenticated, or presented bad credentials or a bad token. Messages stay generic on purpose. */
public class UnauthorizedException extends DomainException {
    public UnauthorizedException(String errorCode, String message) {
        super(errorCode, message);
    }
}
