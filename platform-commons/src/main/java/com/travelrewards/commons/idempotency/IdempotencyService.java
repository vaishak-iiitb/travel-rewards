package com.travelrewards.commons.idempotency;

import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Implements the {@code Idempotency-Key} header behaviour from ADR-20:
 *
 * <ol>
 *   <li>{@link #begin} does {@code INSERT ... ON CONFLICT (scope, idem_key) DO NOTHING}
 *       with status {@code IN_PROGRESS}.</li>
 *   <li>If the insert won (1 row), the caller gets {@link IdempotencyOutcome.Proceed}:
 *       run the business logic, then call {@link #complete}.</li>
 *   <li>If the insert lost (0 rows, a row already existed), the existing row
 *       is read and classified: same hash + {@code COMPLETED} -> {@code Replay}
 *       (send back the stored response, do not re-run anything); same hash +
 *       {@code IN_PROGRESS} -> {@code InProgress} (409, request already in
 *       flight); different hash -> {@code PayloadMismatch} (422, key reuse
 *       with a different payload).</li>
 * </ol>
 *
 * <p>This is a two-statement (insert, then maybe select) sequence rather than
 * a single atomic statement. That is safe here: the unique constraint on
 * {@code (scope, idem_key)} is still the only thing that can ever let two
 * concurrent callers both "win" the insert, so at most one caller ever gets
 * {@code Proceed} for a given key - the second one always observes the first
 * one's row (as {@code IN_PROGRESS} or later {@code COMPLETED}) and never
 * runs the business logic twice.
 */
public class IdempotencyService {

    private final JdbcClient jdbcClient;

    public IdempotencyService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public IdempotencyOutcome begin(String scope, String idemKey, String requestHash) {
        int inserted = jdbcClient.sql("""
                INSERT INTO idempotency_keys (scope, idem_key, request_hash, status)
                VALUES (:scope, :idemKey, :requestHash, 'IN_PROGRESS')
                ON CONFLICT (scope, idem_key) DO NOTHING
                """)
                .param("scope", scope)
                .param("idemKey", idemKey)
                .param("requestHash", requestHash)
                .update();

        if (inserted == 1) {
            return new IdempotencyOutcome.Proceed();
        }

        ExistingRow existing = jdbcClient.sql("""
                SELECT status, request_hash, response_status, response_body
                FROM idempotency_keys
                WHERE scope = :scope AND idem_key = :idemKey
                """)
                .param("scope", scope)
                .param("idemKey", idemKey)
                .query((rs, rowNum) -> new ExistingRow(
                        rs.getString("status"),
                        rs.getString("request_hash"),
                        (Integer) rs.getObject("response_status"),
                        rs.getString("response_body")))
                .optional()
                .orElseThrow(() -> new IllegalStateException(
                        "idempotency_keys row for scope=%s idemKey=%s vanished between insert and read"
                                .formatted(scope, idemKey)));

        if (!existing.requestHash().equals(requestHash)) {
            return new IdempotencyOutcome.PayloadMismatch();
        }
        if ("IN_PROGRESS".equals(existing.status())) {
            return new IdempotencyOutcome.InProgress();
        }
        return new IdempotencyOutcome.Replay(existing.responseStatus(), existing.responseBodyJson());
    }

    public void complete(String scope, String idemKey, int responseStatus, String responseBodyJson) {
        jdbcClient.sql("""
                UPDATE idempotency_keys
                SET status = 'COMPLETED', response_status = :responseStatus, response_body = CAST(:responseBody AS JSONB)
                WHERE scope = :scope AND idem_key = :idemKey
                """)
                .param("responseStatus", responseStatus)
                .param("responseBody", responseBodyJson)
                .param("scope", scope)
                .param("idemKey", idemKey)
                .update();
    }

    /**
     * True if a response is already stored for this (scope, key). A plain read, no lock: callers use
     * it only to skip a pre-check (e.g. an advisory remote call) that a replay must not repeat. The
     * authoritative decision is still {@link #begin}.
     */
    public boolean isCompleted(String scope, String idemKey) {
        return jdbcClient.sql("""
                SELECT EXISTS (SELECT 1 FROM idempotency_keys
                               WHERE scope = :scope AND idem_key = :idemKey AND status = 'COMPLETED')
                """)
                .param("scope", scope)
                .param("idemKey", idemKey)
                .query(Boolean.class).single();
    }

    private record ExistingRow(String status, String requestHash, Integer responseStatus, String responseBodyJson) {}
}
