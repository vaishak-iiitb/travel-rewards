package com.travelrewards.commons.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.error.BadRequestException;
import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.ValidationException;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a mutating HTTP operation under an {@code Idempotency-Key} (ADR-20).
 *
 * <p>The key row, the business effect and the stored response are written in
 * <b>one</b> database transaction:
 * <ul>
 *   <li>If the action throws, everything rolls back, including the key row. A
 *       retry with the same key runs the action again. Nothing half-done is
 *       ever recorded as "done", and no key is left stuck in IN_PROGRESS by a
 *       crash.</li>
 *   <li>A concurrent request with the same key blocks on the primary key of
 *       {@code idempotency_keys} until the first transaction ends, then sees
 *       COMPLETED and replays (or, if the first rolled back, proceeds itself).
 *       So the action runs at most once per (scope, key) that committed.</li>
 * </ul>
 * The action must therefore touch only this service's own database (it joins
 * the transaction through the shared DataSource). Calls to other services do
 * not belong inside it.
 *
 * <p>Only successful responses are stored. A business error (409 insufficient
 * balance, 404) is not remembered: a retry re-evaluates against current state.
 * The trade-off is written up in docs/notes/rest-api-design.md.
 */
public class IdempotentExecutor {

    public static final String HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";
    public static final int MAX_KEY_LENGTH = 255;

    private final IdempotencyService service;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    public IdempotentExecutor(IdempotencyService service, DataSource dataSource, ObjectMapper mapper) {
        this.service = service;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.mapper = mapper;
    }

    /**
     * @param scope   who owns the key (user id or service principal): keys never collide across callers
     * @param key     the Idempotency-Key header value
     * @param request what identifies "the same request" (operation name, path ids, body); hashed
     * @param action  the business operation; its body is serialized with the API's ObjectMapper and stored
     */
    public ResponseEntity<String> execute(String scope, String key, Object request, Supplier<ResponseEntity<?>> action) {
        validateKey(key);
        String hash = RequestHasher.sha256(request);
        return tx.execute(status -> switch (service.begin(scope, key, hash)) {
            case IdempotencyOutcome.Proceed p -> {
                ResponseEntity<?> response = action.get();
                String body = write(response.getBody());
                service.complete(scope, key, response.getStatusCode().value(), body);
                yield json(response.getStatusCode().value(), body, false);
            }
            case IdempotencyOutcome.Replay r -> json(r.responseStatus(), r.responseBodyJson(), true);
            case IdempotencyOutcome.InProgress i -> throw new ConflictException("IDEMPOTENCY_KEY_IN_PROGRESS",
                    "A request with this Idempotency-Key is still being processed");
            case IdempotencyOutcome.PayloadMismatch m -> throw new ValidationException("IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different request");
        });
    }

    /**
     * True if this key already has a stored response, so {@link #execute} would replay it. Lets a
     * controller skip work that must run outside the transaction (a read-only call to another
     * service) on a replay, so the replay returns the original answer even if that check would now
     * fail. A race between this read and execute is harmless: execute still decides.
     */
    public boolean isCompleted(String scope, String key) {
        validateKey(key);
        return service.isCompleted(scope, key);
    }

    static void validateKey(String key) {
        if (key == null || key.isBlank()) {
            throw new BadRequestException("IDEMPOTENCY_KEY_REQUIRED", "The Idempotency-Key header is required");
        }
        if (key.length() > MAX_KEY_LENGTH || !key.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw new BadRequestException("IDEMPOTENCY_KEY_INVALID",
                    "Idempotency-Key must be 1-" + MAX_KEY_LENGTH + " printable ASCII characters");
        }
    }

    private String write(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Response body is not serializable", e);
        }
    }

    private static ResponseEntity<String> json(int status, String body, boolean replayed) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.valueOf(status))
                .header(REPLAYED_HEADER, Boolean.toString(replayed));
        if (body == null || "null".equals(body)) {
            return builder.build();
        }
        return builder.contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
