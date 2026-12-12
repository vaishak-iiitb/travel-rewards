package com.travelrewards.booking.inventory;

import java.util.OptionalInt;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public class FareBucketRepository {

    private final JdbcClient jdbc;

    public FareBucketRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The one statement that prevents overselling (ADR-17). Under READ COMMITTED, a second
     * concurrent UPDATE on the same row waits for the first's row lock, then Postgres re-evaluates
     * the WHERE clause against the row as the first left it (EvalPlanQual). If the seats are gone the
     * predicate is now false and 0 rows come back: sold out, no negative count, no retry loop.
     *
     * @return seats left after the decrement, or empty when fewer than {@code n} were available
     */
    public OptionalInt tryReserve(UUID bucketId, int n) {
        return jdbc.sql("""
                UPDATE fare_buckets SET seats_available = seats_available - :n, version = version + 1
                WHERE id = :id AND seats_available >= :n
                RETURNING seats_available""")
                .param("n", n).param("id", bucketId)
                .query(Integer.class).optional()
                .map(OptionalInt::of).orElse(OptionalInt.empty());
    }

    /** Gives seats back. CHECK (seats_available <= seats_total) refuses a double restore. */
    public void restore(UUID bucketId, int n) {
        int updated = jdbc.sql("UPDATE fare_buckets SET seats_available = seats_available + :n, version = version + 1 WHERE id = :id")
                .param("n", n).param("id", bucketId).update();
        if (updated != 1) {
            throw new IllegalStateException("fare bucket " + bucketId + " not found while restoring " + n + " seats");
        }
    }

    public int seatsAvailable(UUID bucketId) {
        return jdbc.sql("SELECT seats_available FROM fare_buckets WHERE id = :id").param("id", bucketId)
                .query(Integer.class).single();
    }
}
