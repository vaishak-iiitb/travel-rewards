package com.travelrewards.rewards.txn;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.cardtxn.CardTransactionPayload;
import com.travelrewards.rewards.rules.EarnDecision;
import com.travelrewards.rewards.txn.TxnTransitions.Decision;
import com.travelrewards.rewards.wallet.ClawbackResult;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies one card-transaction event in ONE database transaction. S10's
 * Kafka listener calls {@link #handle} and acknowledges the offset only
 * after it returns (APPLIED/DUPLICATE) - or routes to retry/DLQ on
 * OUT_OF_ORDER/ILLEGAL or an exception.
 *
 * <p>Two idempotency layers on purpose:
 * <ol>
 *   <li><b>Business key</b> - the state machine (a second CLEARED is
 *       DUPLICATE) plus the ledger's UNIQUE(EARN, externalTxnId).</li>
 *   <li><b>Message id</b> - card_transaction_events.message_id UNIQUE, which
 *       catches an event id replayed against a DIFFERENT transaction.</li>
 * </ol>
 * OUT_OF_ORDER events are deliberately NOT recorded: recording one would make
 * its later retry look like a replay and be rejected.
 *
 * <p>Lock order: transaction advisory lock -> (user/card provisioning) ->
 * transaction row -> wallet row -> lot rows. One order everywhere, so no deadlocks.
 */
public class CardTransactionEventHandler {

    private final CardTransactionRepository txnRepository;
    private final UserCardProvisioner provisioner;
    private final EarnService earnService;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public CardTransactionEventHandler(CardTransactionRepository txnRepository, UserCardProvisioner provisioner,
                                       EarnService earnService, Clock clock, DataSource dataSource) {
        this.txnRepository = txnRepository;
        this.provisioner = provisioner;
        this.earnService = earnService;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /** @throws IllegalArgumentException for an unknown event type, before any database work */
    public HandlingOutcome handle(EventEnvelope<CardTransactionPayload> envelope) {
        TxnEventType eventType = TxnEventType.fromWireName(envelope.eventType());
        CardTransactionPayload payload = envelope.payload();
        String payloadJson = toJson(payload);
        Instant occurredAt = envelope.occurredAt() != null ? envelope.occurredAt() : clock.instant();

        return transactionTemplate.execute(status -> {
            txnRepository.lockTransactionId(payload.externalTxnId());

            Optional<CardTransactionRecord> existing = txnRepository.findForUpdate(payload.externalTxnId());
            Decision decision = TxnTransitions.decide(existing.map(CardTransactionRecord::status).orElse(null), eventType);
            if (decision.result() != TransitionResult.APPLIED) {
                return HandlingOutcome.of(decision.result());
            }

            CardTransactionRecord txn;
            if (existing.isEmpty()) {
                UUID txnId = Ids.newId(clock);
                provisioner.ensureExists(payload.userId(), payload.cardId());
                txnRepository.insertAuthorized(txnId, payload, occurredAt);
                txn = new CardTransactionRecord(txnId, payload.externalTxnId(), payload.cardId(), payload.userId(),
                        payload.merchantName(), payload.mcc(), payload.category(), payload.amountPaise(),
                        payload.currency(), TxnStatus.AUTHORIZED, 0L);
            } else {
                txn = existing.get();
                if (decision.next() == TxnStatus.CLEARED) {
                    txnRepository.markCleared(txn.id(), occurredAt);
                } else {
                    txnRepository.updateStatus(txn.id(), decision.next());
                }
                txn = txn.withStatus(decision.next());
            }

            boolean firstUse = txnRepository.recordEvent(Ids.newId(clock), txn.id(), envelope.eventType(),
                    envelope.eventId(), occurredAt, payloadJson);
            if (!firstUse) {
                // This event id was already applied to some other transaction. Undo everything
                // (including a just-inserted row) and report it as a duplicate.
                status.setRollbackOnly();
                return HandlingOutcome.of(TransitionResult.DUPLICATE);
            }

            EarnDecision earn = null;
            ClawbackResult clawback = null;
            if (decision.next() == TxnStatus.CLEARED) {
                earn = earnService.earn(txn, envelope.eventId());
            } else if (decision.next() == TxnStatus.REFUNDED) {
                clawback = earnService.refund(txn, envelope.eventId());
            }
            return new HandlingOutcome(TransitionResult.APPLIED, earn, clawback);
        });
    }

    private static String toJson(CardTransactionPayload payload) {
        try {
            return EventJsonMapper.INSTANCE.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize card transaction payload", e);
        }
    }
}
