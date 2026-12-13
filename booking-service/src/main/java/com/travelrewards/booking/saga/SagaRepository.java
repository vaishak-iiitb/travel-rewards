package com.travelrewards.booking.saga;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** saga_instances and saga_step_log. Every write is guarded by the row's version (optimistic). */
public class SagaRepository {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public SagaRepository(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public Optional<Saga> find(UUID sagaId) {
        return jdbc.sql("""
                SELECT id, booking_id, state, attempt, next_retry_at, version, context::text AS context
                FROM saga_instances WHERE id = :id""")
                .param("id", sagaId)
                .query((rs, n) -> new Saga((UUID) rs.getObject("id"), (UUID) rs.getObject("booking_id"),
                        SagaState.valueOf(rs.getString("state")), rs.getInt("attempt"),
                        rs.getTimestamp("next_retry_at").toInstant(), rs.getLong("version"), read(rs.getString("context"))))
                .optional();
    }

    public Optional<UUID> findIdByBooking(UUID bookingId) {
        return jdbc.sql("SELECT id FROM saga_instances WHERE booking_id = :b").param("b", bookingId).query(UUID.class).optional();
    }

    /**
     * Takes the saga for one step: bumps the version and pushes next_retry_at out to {@code leaseUntil},
     * so no other worker finds it due until this one records a result or the lease runs out (crash).
     * Only one of several concurrent claimers can match {@code version}.
     */
    public boolean claim(UUID sagaId, long version, Instant now, Instant leaseUntil) {
        return jdbc.sql("""
                UPDATE saga_instances SET version = version + 1, next_retry_at = :lease, updated_at = :now
                WHERE id = :id AND version = :version AND next_retry_at <= :now
                  AND state NOT IN ('CONFIRMED', 'COMPENSATED', 'CANCELLED')""")
                .param("id", sagaId).param("version", version).param("now", Timestamp.from(now))
                .param("lease", Timestamp.from(leaseUntil)).update() == 1;
    }

    /** Records a step's result. False if the claim was lost (lease ran out and another worker took over). */
    public boolean record(UUID sagaId, long claimedVersion, SagaState state, int attempt, Instant nextRetryAt,
                          Map<String, Object> context, Instant now) {
        return jdbc.sql("""
                UPDATE saga_instances
                SET state = :state, attempt = :attempt, next_retry_at = :next, context = CAST(:context AS JSONB),
                    version = version + 1, updated_at = :now
                WHERE id = :id AND version = :version""")
                .param("id", sagaId).param("version", claimedVersion).param("state", state.name())
                .param("attempt", attempt).param("next", Timestamp.from(nextRetryAt))
                .param("context", write(context)).param("now", Timestamp.from(now)).update() == 1;
    }

    public void log(UUID sagaId, BookingStep step, SagaState.Direction direction, String outcome, String detail, Instant at) {
        jdbc.sql("""
                INSERT INTO saga_step_log (saga_id, step, direction, outcome, detail, at)
                VALUES (:saga, :step, :direction, :outcome, :detail, :at)""")
                .param("saga", sagaId).param("step", step.name()).param("direction", direction.name())
                .param("outcome", outcome).param("detail", detail == null ? null : truncate(detail))
                .param("at", Timestamp.from(at)).update();
    }

    /** The booking follows its saga's terminal state, in the same transaction. False if it had already left PENDING. */
    public boolean finishBooking(UUID bookingId, String status, String failureReason, Instant now) {
        return jdbc.sql("""
                UPDATE bookings SET status = :status, failure_reason = :reason, updated_at = :now
                WHERE id = :id AND status = 'PENDING'""")
                .param("id", bookingId).param("status", status).param("reason", failureReason)
                .param("now", Timestamp.from(now)).update() == 1;
    }

    /** The cancellation saga finished: CANCELLING -> CANCELLED. False if the booking was not CANCELLING. */
    public boolean finishCancellation(UUID bookingId, Instant now) {
        return jdbc.sql("""
                UPDATE bookings SET status = 'CANCELLED', updated_at = :now
                WHERE id = :id AND status = 'CANCELLING'""")
                .param("id", bookingId).param("now", Timestamp.from(now)).update() == 1;
    }

    /**
     * Re-opens a CONFIRMED saga into {@code state} (its first cancellation step), due now. Joins the
     * caller's transaction, which also moves the booking to CANCELLING. False if it was not CONFIRMED.
     */
    public boolean reopenForCancellation(UUID bookingId, SagaState state, Instant now) {
        return jdbc.sql("""
                UPDATE saga_instances SET state = :state, attempt = 0, next_retry_at = :now, version = version + 1,
                       updated_at = :now
                WHERE booking_id = :b AND state = 'CONFIRMED'""")
                .param("b", bookingId).param("state", state.name()).param("now", Timestamp.from(now)).update() == 1;
    }

    /**
     * Unfinished sagas whose booking is older than {@code createdBefore}. A healthy saga ends within
     * seconds, and every pre-pivot path ends within the hold's hard cap, so anything left is retrying
     * something that will not fix itself (rewards or payment down, an expired reservation) and needs eyes.
     */
    public int countStuck(Instant createdBefore) {
        return jdbc.sql("""
                SELECT COUNT(*)::int FROM saga_instances s JOIN bookings b ON b.id = s.booking_id
                WHERE s.state NOT IN ('CONFIRMED', 'COMPENSATED', 'CANCELLED') AND b.created_at < :before""")
                .param("before", Timestamp.from(createdBefore)).query(Integer.class).single();
    }

    /** Sagas that are due (not terminal, next_retry_at passed), oldest first. Served by idx_saga_due. */
    public List<UUID> due(Instant now, int limit) {
        return jdbc.sql("""
                SELECT id FROM saga_instances
                WHERE state NOT IN ('CONFIRMED', 'COMPENSATED', 'CANCELLED') AND next_retry_at <= :now
                ORDER BY next_retry_at LIMIT :limit""")
                .param("now", Timestamp.from(now)).param("limit", limit).query(UUID.class).list();
    }

    private Map<String, Object> read(String json) {
        try {
            return mapper.readValue(json, MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("saga context is not JSON", e);
        }
    }

    private String write(Map<String, Object> context) {
        try {
            return mapper.writeValueAsString(context);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String s) {
        return s.length() <= 500 ? s : s.substring(0, 500);
    }
}
