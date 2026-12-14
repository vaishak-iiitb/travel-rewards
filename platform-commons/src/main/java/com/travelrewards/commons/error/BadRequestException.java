package com.travelrewards.commons.error;

/** The request is malformed (missing header, unreadable cursor): the client must change it. Maps to 400. */
public class BadRequestException extends DomainException {

    public BadRequestException(String errorCode, String message) {
        super(errorCode, message);
    }
}
