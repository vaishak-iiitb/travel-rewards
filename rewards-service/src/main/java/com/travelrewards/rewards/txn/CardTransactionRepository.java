package com.travelrewards.rewards.txn;

import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.rewards.rules.RuleContribution;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * SQL for {@code card_transactions}, {@code card_transaction_events} and
 * {@code earn_decisions}. Every method must run inside the caller's
 * transaction ({@link CardTransactionEventHandler} owns it): the advisory
 * lock and {@code FOR UPDATE} are released at transaction end, so outside a
 * transaction they protect nothing.
 */
public class CardTransactionRepository {

    private final JdbcClient jdbcClient;

    public CardTransactionRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * Serializes every handler working on the same external transaction id
     * until the surrounding transaction ends. Needed because the very first
     * event for a transaction has no row yet, and a row lock cannot lock a
     * row that does not exist. {@code pg_advisory_xact_lock} returns void, so
     * the mapper never reads the column.
     */
    public void lockTransactionId(String externalTxnId) {
        jdbcClient.sql("SELECT pg_advisory_xact_lock(hashtextextended(CAST(:key AS text), 0))")
                .param("key", externalTxnId)
                .query((rs, rowNum) -> rowNum)
                .list();
    }

    public Optional<CardTransactionRecord> findForUpdate(String externalTxnId) {
        return jdbcClient.sql("""
                SELECT id, external_txn_id, card_id, user_id, merchant_name, mcc, category,
                       amount_paise, currency, status, version
                FROM card_transactions
                WHERE external_txn_id = :externalTxnId
                FOR UPDATE
                """)
                .param("externalTxnId", externalTxnId)
                .query(this::mapRow)
                .optional();
    }

    /** Creates the row in AUTHORIZED state. */
    public void insertAuthorized(UUID id, CardTransactionPayload p, Instant authorizedAt) {
        jdbcClient.sql("""
                INSERT INTO card_transactions
                  (id, external_txn_id, card_id, user_id, merchant_name, mcc, category,
                   amount_paise, currency, status, authorized_at, version)
                VALUES
                  (:id, :externalTxnId, :cardId, :userId, :merchantName, :mcc, :category,
                   :amountPaise, :currency, 'AUTHORIZED', :authorizedAt, 0)
                """)
                .param("id", id)
                .param("externalTxnId", p.externalTxnId())
                .param("cardId", p.cardId())
                .param("userId", p.userId())
                .param("merchantName", p.merchantName())
                .param("mcc", p.mcc())
                .param("category", p.category())
                .param("amountPaise", p.amountPaise())
                .param("currency", p.currency())
                .param("authorizedAt", Timestamp.from(authorizedAt))
                .update();
    }

    public void updateStatus(UUID id, TxnStatus status) {
        jdbcClient.sql("UPDATE card_transactions SET status = :status, version = version + 1 WHERE id = :id")
                .param("status", status.name())
                .param("id", id)
                .update();
    }

    public void markCleared(UUID id, Instant clearedAt) {
        jdbcClient.sql("""
                UPDATE card_transactions
                SET status = 'CLEARED', cleared_at = :clearedAt, version = version + 1
                WHERE id = :id
                """)
                .param("clearedAt", Timestamp.from(clearedAt))
                .param("id", id)
                .update();
    }

    /**
     * Records that this Kafka event id was applied. Returns false if the id
     * was already recorded - the message-id idempotency layer.
     */
    public boolean recordEvent(UUID id, UUID cardTransactionId, String eventType, UUID messageId,
                               Instant occurredAt, String payloadJson) {
        int inserted = jdbcClient.sql("""
                INSERT INTO card_transaction_events (id, card_transaction_id, event_type, message_id, occurred_at, payload)
                VALUES (:id, :cardTransactionId, :eventType, :messageId, :occurredAt, CAST(:payload AS JSONB))
                ON CONFLICT (message_id) DO NOTHING
                """)
                .param("id", id)
                .param("cardTransactionId", cardTransactionId)
                .param("eventType", eventType)
                .param("messageId", messageId)
                .param("occurredAt", Timestamp.from(occurredAt))
                .param("payload", payloadJson)
                .update();
        return inserted == 1;
    }

    public void insertEarnDecision(UUID id, UUID cardTransactionId, RuleContribution contribution, UUID journalId) {
        jdbcClient.sql("""
                INSERT INTO earn_decisions (id, card_transaction_id, rule_id, rule_version, coins, journal_id)
                VALUES (:id, :cardTransactionId, :ruleId, :ruleVersion, :coins, :journalId)
                """)
                .param("id", id)
                .param("cardTransactionId", cardTransactionId)
                .param("ruleId", contribution.ruleId())
                .param("ruleVersion", contribution.ruleVersion())
                .param("coins", contribution.coins())
                .param("journalId", journalId)
                .update();
    }

    public long sumEarnedCoins(UUID cardTransactionId) {
        Long sum = jdbcClient.sql("SELECT COALESCE(SUM(coins), 0) FROM earn_decisions WHERE card_transaction_id = :id")
                .param("id", cardTransactionId)
                .query(Long.class)
                .single();
        return sum == null ? 0L : sum;
    }

    private CardTransactionRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new CardTransactionRecord(
                (UUID) rs.getObject("id"),
                rs.getString("external_txn_id"),
                (UUID) rs.getObject("card_id"),
                (UUID) rs.getObject("user_id"),
                rs.getString("merchant_name"),
                rs.getString("mcc"),
                rs.getString("category"),
                rs.getLong("amount_paise"),
                rs.getString("currency"),
                TxnStatus.valueOf(rs.getString("status")),
                rs.getLong("version"));
    }
}
