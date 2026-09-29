package com.travelrewards.commons.error;

/** A wallet/coin/inventory operation was rejected because the available amount was insufficient. Maps to 409. */
public class InsufficientBalanceException extends DomainException {
    public InsufficientBalanceException(String message) {
        super("INSUFFICIENT_BALANCE", message);
    }
}
