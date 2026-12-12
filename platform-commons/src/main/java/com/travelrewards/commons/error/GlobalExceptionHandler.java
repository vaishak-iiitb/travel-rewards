package com.travelrewards.commons.error;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Translates exceptions into RFC 7807 {@link ProblemDetail} responses, the
 * same shape in every service: {@code type, title, status, detail, instance}
 * plus {@code error_code} (and {@code fields} for validation), in snake_case like the rest of the API.
 *
 * <p>Status mapping: {@link UnauthorizedException} -> 401, {@link NotFoundException}
 * -> 404, {@link ConflictException} and {@link InsufficientBalanceException} -> 409,
 * {@link ValidationException} and bean-validation failures ({@code @Valid}) -> 422,
 * other domain exceptions -> 400. Standard Spring MVC errors (malformed JSON 400,
 * unknown route 404, wrong method 405, unsupported media type 415, ...) are
 * handled by {@link ResponseEntityExceptionHandler} with their proper status.
 * Anything else -> 500, deliberately generic so internals never leak.
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(UnauthorizedException.class)
    public ProblemDetail handleUnauthorized(UnauthorizedException ex) {
        return problem(HttpStatus.UNAUTHORIZED, ex);
    }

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
        return problem(HttpStatus.BAD_REQUEST, ex);
    }

    @ExceptionHandler(Exception.class)
    public ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred.");
        pd.setProperty("error_code", "INTERNAL_ERROR");
        return pd;
    }

    /** {@code @Valid} body failures: 422 with one message per field, consistent with {@link ValidationException}. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            fields.putIfAbsent(snake(error.getField()), error.getDefaultMessage());
        }
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, "Request validation failed");
        pd.setProperty("error_code", "VALIDATION_FAILED");
        pd.setProperty("fields", fields);
        return ResponseEntity.unprocessableEntity().headers(headers).body(pd);
    }

    /** Field names in the same snake_case the JSON bodies use (refreshToken -> refresh_token). */
    static String snake(String field) {
        return field.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT);
    }

    private ProblemDetail problem(HttpStatus status, DomainException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, ex.getMessage());
        pd.setProperty("error_code", ex.errorCode());
        return pd;
    }
}
