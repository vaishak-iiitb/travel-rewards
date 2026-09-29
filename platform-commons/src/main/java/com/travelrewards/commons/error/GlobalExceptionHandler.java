package com.travelrewards.commons.error;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates the domain exception hierarchy into RFC 7807 {@link ProblemDetail}
 * responses. Every service includes this (via the shared module) so error
 * shapes are consistent across rewards-service, booking-service and
 * payment-simulator without each one re-implementing an exception handler.
 *
 * <p>Status mapping: {@link NotFoundException} -> 404, {@link ConflictException}
 * -> 409, {@link InsufficientBalanceException} -> 409, {@link ValidationException}
 * -> 422, anything else unhandled -> 500 (deliberately generic: never leak
 * internals of an unexpected exception to the client).
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(NotFoundException.class)
    public ProblemDetail handleNotFound(NotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, ex);
    }

    @ExceptionHandler({ConflictException.class, InsufficientBalanceException.class})
    public ProblemDetail handleConflict(DomainException ex) {
        return problem(HttpStatus.CONFLICT, ex);
    }

    @ExceptionHandler(ValidationException.class)
    public ProblemDetail handleValidation(ValidationException ex) {
        return problem(HttpStatus.UNPROCESSABLE_ENTITY, ex);
    }

    @ExceptionHandler(DomainException.class)
    public ProblemDetail handleOtherDomain(DomainException ex) {
        // Any future DomainException subclass that forgets to register a specific
        // handler above still gets a safe, informative 400 rather than a 500.
        return problem(HttpStatus.BAD_REQUEST, ex);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred.");
        pd.setProperty("errorCode", "INTERNAL_ERROR");
        return pd;
    }

    private ProblemDetail problem(HttpStatus status, DomainException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, ex.getMessage());
        pd.setProperty("errorCode", ex.errorCode());
        return pd;
    }
}
