package com.travelrewards.booking.clients;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * One downstream service behind timeouts, a retry, a circuit breaker and a bulkhead (ADR-23).
 * Decoration order, outside in: Retry(CircuitBreaker(Bulkhead(call))). A retry waits outside the
 * bulkhead, so it does not hold a slot while sleeping; every attempt is seen by the breaker; an
 * open breaker or a full bulkhead ends the call at once (retrying would only add load).
 *
 * <p>Only "unknown or not attempted" failures are retried and counted by the breaker. A 4xx is the
 * other side working correctly: neither retried nor held against the downstream's health.
 */
public class ResilientHttp {

    /** Thrown inside the decorated call for a failure worth retrying; mapped to {@link RemoteResult.Unavailable}. */
    static final class RetryableFailure extends RuntimeException {
        final boolean maybeExecuted;

        RetryableFailure(String message, boolean maybeExecuted) {
            super(message, null, false, false);
            this.maybeExecuted = maybeExecuted;
        }
    }

    private final String name;
    private final RestClient http;
    private final ObjectMapper mapper;
    private final Retry retry;
    private final CircuitBreaker breaker;
    private final Bulkhead bulkhead;
    private final MeterRegistry meters;

    public ResilientHttp(String name, String baseUrl, ResilienceSettings s, ObjectMapper mapper, MeterRegistry meters) {
        this.name = name;
        this.mapper = mapper;
        this.meters = meters;
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1) // the services speak HTTP/1.1; no h2c upgrade dance
                        .connectTimeout(s.connectTimeout()).build());
        factory.setReadTimeout(s.readTimeout());
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.retry = Retry.of(name, RetryConfig.custom()
                .maxAttempts(s.maxAttempts())
                .intervalFunction(IntervalFunction.ofExponentialRandomBackoff(s.firstBackoff(), 2.0, 0.5))
                .retryExceptions(RetryableFailure.class)
                .ignoreExceptions(CallNotPermittedException.class, BulkheadFullException.class)
                .build());
        this.breaker = CircuitBreaker.of(name, CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(s.breakerWindow())
                .minimumNumberOfCalls(s.breakerMinimumCalls())
                .failureRateThreshold(s.breakerFailureRatePct())
                .waitDurationInOpenState(s.breakerOpenFor())
                .permittedNumberOfCallsInHalfOpenState(3)
                .recordExceptions(RetryableFailure.class)
                .ignoreExceptions(BulkheadFullException.class) // our own limit, not the downstream's health
                .build());
        this.bulkhead = Bulkhead.of(name, BulkheadConfig.custom()
                .maxConcurrentCalls(s.maxConcurrent())
                .maxWaitDuration(s.maxWaitForSlot())
                .build());
        breaker.getEventPublisher().onStateTransition(e ->
                meters.counter("booking.client.breaker.transition", "client", name,
                        "to", e.getStateTransition().getToState().name()).increment());
    }

    public CircuitBreaker.State breakerState() {
        return breaker.getState();
    }

    /** POST {@code path} with a JSON body and headers; {@code parse} turns a 2xx (or an {@code okStatuses} 4xx) body into T. */
    public <T> RemoteResult<T> post(String op, String path, Object body, Map<String, String> headers,
                                    Function<JsonNode, T> parse, int... okStatuses) {
        return call(op, () -> http.post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> headers.forEach(h::set))
                .body(body == null ? Map.of() : body)
                .retrieve().toEntity(String.class), parse, okStatuses);
    }

    /** GET {@code path}, through the same timeouts, retry, breaker and bulkhead as {@link #post}. */
    public <T> RemoteResult<T> get(String op, String path, Map<String, String> headers,
                                   Function<JsonNode, T> parse, int... okStatuses) {
        return call(op, () -> http.get().uri(path)
                .headers(h -> headers.forEach(h::set))
                .retrieve().toEntity(String.class), parse, okStatuses);
    }

    private <T> RemoteResult<T> call(String op, Supplier<ResponseEntity<String>> request,
                                     Function<JsonNode, T> parse, int... okStatuses) {
        java.util.concurrent.atomic.AtomicReference<RetryableFailure> lastFailure = new java.util.concurrent.atomic.AtomicReference<>();
        Supplier<RemoteResult<T>> attempt = () -> once(lastFailure, request, parse, okStatuses);
        Supplier<RemoteResult<T>> decorated = Retry.decorateSupplier(retry,
                CircuitBreaker.decorateSupplier(breaker, Bulkhead.decorateSupplier(bulkhead, attempt)));
        RemoteResult<T> result;
        try {
            result = decorated.get();
        } catch (RetryableFailure e) {
            result = new RemoteResult.Unavailable<>(e.getMessage(), e.maybeExecuted);
        } catch (CallNotPermittedException e) {
            result = new RemoteResult.Unavailable<>(name + " circuit open", earlierAttemptMayHaveRun(lastFailure));
        } catch (BulkheadFullException e) {
            result = new RemoteResult.Unavailable<>(name + " bulkhead full", earlierAttemptMayHaveRun(lastFailure));
        }
        meters.counter("booking.client.call", "client", name, "op", op,
                "result", result.getClass().getSimpleName().toLowerCase()).increment();
        return result;
    }

    /** The breaker can open (or the bulkhead fill) between retries: an earlier attempt of this call may still have run. */
    private static boolean earlierAttemptMayHaveRun(java.util.concurrent.atomic.AtomicReference<RetryableFailure> last) {
        RetryableFailure f = last.get();
        return f != null && f.maybeExecuted;
    }

    private <T> RemoteResult<T> once(java.util.concurrent.atomic.AtomicReference<RetryableFailure> lastFailure,
                                     Supplier<ResponseEntity<String>> call, Function<JsonNode, T> parse, int... okStatuses) {
        try {
            return attemptOnce(call, parse, okStatuses);
        } catch (RetryableFailure f) {
            RetryableFailure previous = lastFailure.get();
            lastFailure.set(previous != null && previous.maybeExecuted && !f.maybeExecuted
                    ? new RetryableFailure(f.getMessage(), true) : f);
            throw lastFailure.get();
        }
    }

    private <T> RemoteResult<T> attemptOnce(Supplier<ResponseEntity<String>> call, Function<JsonNode, T> parse, int... okStatuses) {
        try {
            ResponseEntity<String> r = call.get();
            return new RemoteResult.Ok<>(parse.apply(read(r.getBody())));
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            for (int ok : okStatuses) {
                if (ok == status) {
                    return new RemoteResult.Ok<>(parse.apply(read(e.getResponseBodyAsString())));
                }
            }
            JsonNode problem = read(e.getResponseBodyAsString());
            String code = problem.path("error_code").asText("");
            if (status >= 500 || status == 408 || status == 429 || "IDEMPOTENCY_KEY_IN_PROGRESS".equals(code)) {
                throw new RetryableFailure(name + " answered " + status + (code.isEmpty() ? "" : " " + code), true);
            }
            return new RemoteResult.Rejected<>(status, code, problem.path("detail").asText(e.getStatusText()));
        } catch (RuntimeException e) {
            // ResourceAccessException (I/O, read timeout) or a bare CancellationException (Spring's JDK
            // client cancels the exchange when its read timeout fires, see STATE known issues).
            throw new RetryableFailure(name + " " + describe(e), !neverSent(e));
        }
    }

    /** True when the request cannot have reached the other side: refused or timed out while connecting. */
    static boolean neverSent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    private static String describe(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }

    private JsonNode read(String body) {
        try {
            return body == null || body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body);
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    static Map<String, String> headers(String bearer, String idempotencyKey) {
        return Map.of(HttpHeaders.AUTHORIZATION, "Bearer " + bearer, "Idempotency-Key", idempotencyKey);
    }
}
