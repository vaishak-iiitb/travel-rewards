package com.travelrewards.commons.error;

/** The requested resource does not exist, or does not belong to the caller (owner-only 404, not 403 - avoids leaking existence). */
public class NotFoundException extends DomainException {
    public NotFoundException(String errorCode, String message) {
        super(errorCode, message);
    }

    public static NotFoundException of(String resource, Object id) {
        return new NotFoundException("NOT_FOUND", "%s not found: %s".formatted(resource, id));
    }
}
