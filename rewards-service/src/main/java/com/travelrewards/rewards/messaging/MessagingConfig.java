package com.travelrewards.rewards.messaging;

import com.travelrewards.events.cardtxn.CardTransactionTopics;
import com.travelrewards.events.rewards.RewardsEventTypes;
import com.travelrewards.rewards.txn.CardTransactionEventHandler;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Random;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/** Kafka consumer wiring for card-transaction events (S10, ADR-12, ADR-14). */
@Configuration
@EnableConfigurationProperties(ConsumerProperties.class)
public class MessagingConfig {

    @Bean
    ConsumerMetrics consumerMetrics(MeterRegistry registry) {
        return new ConsumerMetrics(registry);
    }

    @Bean
    FailureRouter failureRouter(KafkaTemplate<String, String> kafka, Clock clock, ConsumerProperties props,
                                ConsumerMetrics metrics) {
        return new FailureRouter(kafka, clock, props, metrics);
    }

    @Bean
    CardTransactionProcessor cardTransactionProcessor(CardTransactionEventHandler handler, FailureRouter router,
                                                      ConsumerMetrics metrics, ConsumerProperties props) {
        Backoff backoff = new Backoff(props.inProcessBaseBackoff(), props.inProcessMaxBackoff(), new Random());
        return new CardTransactionProcessor(handler, router, metrics, backoff, props.inProcessAttempts(), Thread::sleep);
    }

    @Bean
    CardTransactionListener cardTransactionListener(CardTransactionProcessor processor, Clock clock,
                                                    ConsumerMetrics metrics,
                                                    ObjectProvider<ConsumerFaultInjector> faultInjector) {
        return new CardTransactionListener(processor, clock, metrics, faultInjector);
    }

    /**
     * Only reached when the listener itself throws, i.e. routing to a retry
     * topic or the DLQ failed because Kafka is unavailable. The record is not
     * acknowledged, so it is redelivered every second until the broker comes
     * back. Blocking that partition is correct: nothing can be routed anyway.
     */
    @Bean
    DefaultErrorHandler kafkaErrorHandler() {
        return new DefaultErrorHandler(new FixedBackOff(1_000L, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    @Bean
    DlqReplayer dlqReplayer(ConsumerFactory<String, String> consumerFactory, KafkaTemplate<String, String> kafka) {
        return new DlqReplayer(consumerFactory, kafka);
    }

    @Bean
    @ConditionalOnProperty(name = "rewards.dlq.replay", havingValue = "true")
    DlqReplayRunner dlqReplayRunner(DlqReplayer replayer, ConfigurableApplicationContext context) {
        return new DlqReplayRunner(replayer, context);
    }

    // Topics (ADR-12). KafkaAdmin creates missing ones at startup, and existing ones are left alone.
    @Bean NewTopic cardTransactionsTopic() { return TopicBuilder.name(CardTransactionTopics.MAIN).partitions(CardTransactionTopics.MAIN_PARTITIONS).replicas(1).build(); }
    @Bean NewTopic cardTransactionsRetry5sTopic() { return TopicBuilder.name(CardTransactionTopics.RETRY_5S).partitions(CardTransactionTopics.MAIN_PARTITIONS).replicas(1).build(); }
    @Bean NewTopic cardTransactionsRetry1mTopic() { return TopicBuilder.name(CardTransactionTopics.RETRY_1M).partitions(CardTransactionTopics.MAIN_PARTITIONS).replicas(1).build(); }
    @Bean NewTopic cardTransactionsDlqTopic() { return TopicBuilder.name(CardTransactionTopics.DLQ).partitions(CardTransactionTopics.DLQ_PARTITIONS).replicas(1).build(); }
    @Bean NewTopic rewardsEventsTopic() { return TopicBuilder.name(RewardsEventTypes.TOPIC).partitions(3).replicas(1).build(); }
}
