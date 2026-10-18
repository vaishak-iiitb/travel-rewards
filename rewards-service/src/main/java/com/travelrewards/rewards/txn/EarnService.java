package com.travelrewards.rewards.txn;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.commons.outbox.OutboxRecord;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import com.travelrewards.events.rewards.CoinsClawedBackPayload;
import com.travelrewards.events.rewards.CoinsCreditedPayload;
import com.travelrewards.events.rewards.RewardsEventTypes;
import com.travelrewards.rewards.rules.EarnDecision;
import com.travelrewards.rewards.rules.RuleContribution;
import com.travelrewards.rewards.rules.RuleEngine;
import com.travelrewards.rewards.rules.TxnContext;
import com.travelrewards.rewards.wallet.ClawbackResult;
import com.travelrewards.rewards.wallet.ReservationService;
import com.travelrewards.rewards.wallet.WalletService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Turns a cleared transaction into coins and a refunded one into a clawback.
 * Has no transaction of its own on purpose: it must run inside
 * {@link CardTransactionEventHandler}'s transaction so the credit, the
 * earn_decisions rows, the rule-cap consumption and the outbox event commit
 * or roll back together (ADR-13). {@link WalletService} and
 * {@link ReservationService} open their own TransactionTemplates over the
 * same DataSource, which join the outer transaction rather than starting a
 * new one.
 */
public class EarnService {

    static final String PRODUCER = "rewards-service";
    static final String AGGREGATE_TYPE = "coin_wallet";

    private final RuleEngine ruleEngine;
    private final WalletService walletService;
    private final ReservationService reservationService;
    private final CardTransactionRepository txnRepository;
    private final OutboxRepository outboxRepository;
    private final Clock clock;
    private final int coinExpiryMonths;

    public EarnService(RuleEngine ruleEngine, WalletService walletService, ReservationService reservationService,
                       CardTransactionRepository txnRepository, OutboxRepository outboxRepository,
                       Clock clock, int coinExpiryMonths) {
        this.ruleEngine = ruleEngine;
        this.walletService = walletService;
        this.reservationService = reservationService;
        this.txnRepository = txnRepository;
        this.outboxRepository = outboxRepository;
        this.clock = clock;
        this.coinExpiryMonths = coinExpiryMonths;
    }

    /** Evaluates the rules and credits coins. A zero decision credits nothing and publishes nothing. */
    public EarnDecision earn(CardTransactionRecord txn, UUID causationEventId) {
        EarnDecision decision = ruleEngine.evaluate(
                new TxnContext(txn.category(), txn.amountPaise(), txn.mcc()), txn.userId());
        if (decision.totalCoins() <= 0) {
            return decision;
        }

        Instant now = clock.instant();
        Instant expiresAt = now.atZone(ZoneOffset.UTC).plusMonths(coinExpiryMonths).toInstant();

        UUID journalId = walletService.credit(txn.userId(), decision.totalCoins(), expiresAt, "EARN", txn.externalTxnId());
        for (RuleContribution c : decision.contributions()) {
            txnRepository.insertEarnDecision(Ids.newId(clock), txn.id(), c, journalId);
        }

        List<CoinsCreditedPayload.Contribution> contributions = decision.contributions().stream()
                .map(c -> new CoinsCreditedPayload.Contribution(c.ruleId(), c.ruleVersion(), c.coins()))
                .toList();
        publish(RewardsEventTypes.COINS_CREDITED, txn, causationEventId,
                new CoinsCreditedPayload(txn.userId(), txn.externalTxnId(), decision.totalCoins(), expiresAt, contributions));
        return decision;
    }

    /** Claws back whatever this transaction earned. Returns null (and publishes nothing) if it earned nothing. */
    public ClawbackResult refund(CardTransactionRecord txn, UUID causationEventId) {
        long earned = txnRepository.sumEarnedCoins(txn.id());
        if (earned <= 0) {
            return null;
        }
        ClawbackResult result = reservationService.clawback(txn.userId(), earned, txn.externalTxnId());
        publish(RewardsEventTypes.COINS_CLAWED_BACK, txn, causationEventId,
                new CoinsClawedBackPayload(txn.userId(), txn.externalTxnId(),
                        result.requested(), result.clawedBack(), result.shortfall()));
        return result;
    }

    private <T> void publish(String eventType, CardTransactionRecord txn, UUID causationEventId, T payload) {
        UUID eventId = Ids.newId(clock);
        EventEnvelope<T> envelope = new EventEnvelope<>(
                eventId, eventType, 1, clock.instant(),
                AGGREGATE_TYPE, txn.userId().toString(),   // aggregateId doubles as the Kafka key: per-user ordering
                txn.externalTxnId(), causationEventId.toString(), PRODUCER, payload);
        try {
            outboxRepository.append(new OutboxRecord(
                    eventId, RewardsEventTypes.TOPIC, AGGREGATE_TYPE, txn.userId().toString(),
                    EventJsonMapper.INSTANCE.writeValueAsString(envelope)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize " + eventType + " event", e);
        }
    }
}
