package com.travelrewards.rewards.wallet;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

public class CoinLotAllocationRepository {

    private final JdbcClient jdbcClient;

    public CoinLotAllocationRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void insert(UUID reservationId, UUID lotId, long amount) {
        jdbcClient.sql("""
                INSERT INTO coin_lot_allocations (reservation_id, lot_id, amount)
                VALUES (:reservationId, :lotId, :amount)
                """)
                .param("reservationId", reservationId)
                .param("lotId", lotId)
                .param("amount", amount)
                .update();
    }

    /** What {@link ReservationService#release} walks to restore exactly the lots a reservation consumed. */
    public List<CoinLotAllocation> forReservation(UUID reservationId) {
        return jdbcClient.sql("SELECT reservation_id, lot_id, amount FROM coin_lot_allocations WHERE reservation_id = :reservationId")
                .param("reservationId", reservationId)
                .query(this::mapRow)
                .list();
    }

    private CoinLotAllocation mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CoinLotAllocation(
                (UUID) rs.getObject("reservation_id"),
                (UUID) rs.getObject("lot_id"),
                rs.getLong("amount"));
    }
}
