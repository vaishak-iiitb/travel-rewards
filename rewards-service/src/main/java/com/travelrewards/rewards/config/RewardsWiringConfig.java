package com.travelrewards.rewards.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.idempotency.IdempotencyService;
import com.travelrewards.commons.idempotency.IdempotentExecutor;
import com.travelrewards.rewards.api.RewardsReadRepository;
import com.travelrewards.commons.outbox.OutboxRepository;
import com.travelrewards.commons.outbox.ProcessedMessageRepository;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import com.travelrewards.rewards.rules.RewardCapUsageRepository;
import com.travelrewards.rewards.rules.RewardRuleRepository;
import com.travelrewards.rewards.rules.RuleCache;
import com.travelrewards.rewards.rules.RuleEngine;
import com.travelrewards.rewards.txn.CardTransactionEventHandler;
import com.travelrewards.rewards.txn.CardTransactionRepository;
import com.travelrewards.rewards.txn.EarnService;
import com.travelrewards.rewards.txn.UserCardProvisioner;
import com.travelrewards.rewards.wallet.CoinLotAllocationRepository;
import com.travelrewards.rewards.wallet.CoinLotRepository;
import com.travelrewards.rewards.wallet.CoinReservationRepository;
import com.travelrewards.rewards.wallet.ReservationService;
import com.travelrewards.rewards.wallet.WalletRepository;
import com.travelrewards.rewards.wallet.WalletService;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Wires the rewards domain. The domain classes are plain objects with
 * constructor injection and no Spring annotations, so tests build them by
 * hand exactly as here, and this one file is the whole object graph.
 */
@Configuration
public class RewardsWiringConfig {

    // S13: read API + HTTP idempotency
    @Bean RewardsReadRepository rewardsReadRepository(JdbcClient jdbc) { return new RewardsReadRepository(jdbc); }
    @Bean IdempotencyService idempotencyService(JdbcClient jdbc) { return new IdempotencyService(jdbc); }
    @Bean IdempotentExecutor idempotentExecutor(IdempotencyService service, DataSource dataSource, ObjectMapper mapper) {
        return new IdempotentExecutor(service, dataSource, mapper);
    }

    @Bean WalletRepository walletRepository(JdbcClient jdbc, io.micrometer.core.instrument.MeterRegistry meters) { return new WalletRepository(jdbc, meters); }
    @Bean CoinLotRepository coinLotRepository(JdbcClient jdbc) { return new CoinLotRepository(jdbc); }
    @Bean CoinReservationRepository coinReservationRepository(JdbcClient jdbc) { return new CoinReservationRepository(jdbc); }
    @Bean CoinLotAllocationRepository coinLotAllocationRepository(JdbcClient jdbc) { return new CoinLotAllocationRepository(jdbc); }
    @Bean LedgerAccountRepository ledgerAccountRepository(JdbcClient jdbc, Clock clock) { return new LedgerAccountRepository(jdbc, clock); }
    @Bean LedgerService ledgerService(JdbcClient jdbc, Clock clock) { return new LedgerService(jdbc, clock); }
    @Bean RewardRuleRepository rewardRuleRepository(JdbcClient jdbc) { return new RewardRuleRepository(jdbc); }
    @Bean RuleCache ruleCache(RewardRuleRepository rules) { return new RuleCache(rules); }
    @Bean RewardCapUsageRepository rewardCapUsageRepository(JdbcClient jdbc) { return new RewardCapUsageRepository(jdbc); }
    @Bean CardTransactionRepository cardTransactionRepository(JdbcClient jdbc) { return new CardTransactionRepository(jdbc); }
    @Bean UserCardProvisioner userCardProvisioner(JdbcClient jdbc) { return new UserCardProvisioner(jdbc); }
    @Bean OutboxRepository outboxRepository(JdbcClient jdbc) { return new OutboxRepository(jdbc); }
    @Bean ProcessedMessageRepository processedMessageRepository(JdbcClient jdbc) { return new ProcessedMessageRepository(jdbc); }

    @Bean
    RuleEngine ruleEngine(RuleCache cache, RewardCapUsageRepository capUsage, Clock clock) {
        return new RuleEngine(cache::rules, capUsage, clock);
    }

    @Bean
    WalletService walletService(WalletRepository wallets, CoinLotRepository lots, LedgerService ledger,
                                LedgerAccountRepository accounts, Clock clock, DataSource dataSource) {
        return new WalletService(wallets, lots, ledger, accounts, clock, dataSource);
    }

    @Bean
    ReservationService reservationService(WalletRepository wallets, CoinLotRepository lots,
                                          CoinReservationRepository reservations, CoinLotAllocationRepository allocations,
                                          LedgerService ledger, LedgerAccountRepository accounts, Clock clock,
                                          DataSource dataSource) {
        return new ReservationService(wallets, lots, reservations, allocations, ledger, accounts, clock, dataSource);
    }

    @Bean
    EarnService earnService(RuleEngine engine, WalletService wallets, ReservationService reservations,
                            CardTransactionRepository txns, OutboxRepository outbox, Clock clock,
                            @Value("${rewards.coin-expiry-months:12}") int coinExpiryMonths) {
        return new EarnService(engine, wallets, reservations, txns, outbox, clock, coinExpiryMonths);
    }

    @Bean
    CardTransactionEventHandler cardTransactionEventHandler(CardTransactionRepository txns,
                                                            ProcessedMessageRepository processed,
                                                            UserCardProvisioner provisioner, EarnService earn,
                                                            Clock clock, DataSource dataSource) {
        return new CardTransactionEventHandler(txns, processed, provisioner, earn, clock, dataSource);
    }
}
