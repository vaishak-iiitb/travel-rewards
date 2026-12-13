package com.travelrewards.commons.error;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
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
 * {@link TooManyRequestsException} -> 429 (+ Retry-After),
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

    @ExceptionHandler(BadRequestException.class)
    public ProblemDetail handleBadRequest(BadRequestException ex) {
        return problem(HttpStatus.BAD_REQUEST, ex);
    }

    /** 429; {@code Retry-After} in whole seconds, rounded up, when the limit says when it frees up. */
    @ExceptionHandler(TooManyRequestsException.class)
    public ResponseEntity<ProblemDetail> handleTooManyRequests(TooManyRequestsException ex) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS);
        ex.retryAfter().ifPresent(d -> response.header(HttpHeaders.RETRY_AFTER,
                Long.toString(Math.max(1, (d.toMillis() + 999) / 1000))));
        return response.body(problem(HttpStatus.TOO_MANY_REQUESTS, ex));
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

    /**
     * Constraint annotations on {@code @RequestParam}/{@code @PathVariable} (Spring 6.1 built-in method
     * validation): same 422 shape as a body failure, keyed by the parameter name as sent.
     */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
                                                                            HttpHeaders headers, HttpStatusCode status,
                                                                            WebRequest request) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (ParameterValidationResult result : ex.getParameterValidationResults()) {
            String name = parameterName(result.getMethodParameter());
            result.getResolvableErrors().forEach(e -> fields.putIfAbsent(name, e.getDefaultMessage()));
        }
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, "Request validation failed");
        pd.setProperty("error_code", "VALIDATION_FAILED");
        pd.setProperty("fields", fields);
        return ResponseEntity.unprocessableEntity().headers(headers).body(pd);
    }

    private static String parameterName(MethodParameter parameter) {
        RequestParam rp = parameter.getParameterAnnotation(RequestParam.class);
        if (rp != null && !rp.name().isEmpty()) {
            return rp.name();
        }
        String name = parameter.getParameterName();
        return name == null ? "arg" + parameter.getParameterIndex() : snake(name);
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
