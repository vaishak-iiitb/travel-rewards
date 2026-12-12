package com.travelrewards.rewards.messaging;

import com.travelrewards.events.cardtxn.CardTransactionTopics;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * DLQ replay tool: sends dead-lettered records back to the topic they first
 * arrived on, after the cause has been fixed (a bug deployed, a rule
 * corrected). Replay is safe to repeat because the consumer is idempotent: a
 * record that already took effect is a DUPLICATE the second time.
 *
 * <p>It replays a <b>snapshot</b>: only records already in the DLQ when the
 * run starts. A record that fails again and lands back in the DLQ during the
 * run is not picked up again in that run, so the tool always terminates.
 * Progress is committed per record under its own consumer group
 * ({@value #GROUP_ID}), so an interrupted run resumes where it stopped.
 * Retry state is reset: replayed records carry no attempt count.
 */
public class DlqReplayer {

    public static final String GROUP_ID = "rewards-dlq-replay";
    private static final Logger log = LoggerFactory.getLogger(DlqReplayer.class);
    private static final int MAX_EMPTY_POLLS = 5;

    public record Result(int replayed, Map<String, Integer> byReason) {}

    private final ConsumerFactory<String, String> consumerFactory;
    private final KafkaTemplate<String, String> kafka;

    public DlqReplayer(ConsumerFactory<String, String> consumerFactory, KafkaTemplate<String, String> kafka) {
        this.consumerFactory = consumerFactory;
        this.kafka = kafka;
    }

    public Result replayAll(Duration pollTimeout) {
        int replayed = 0;
        Map<String, Integer> byReason = new HashMap<>();
        try (Consumer<String, String> consumer = consumerFactory.createConsumer(GROUP_ID, "dlq-replay", null)) {
            List<TopicPartition> partitions = consumer.partitionsFor(CardTransactionTopics.DLQ).stream()
                    .map(p -> new TopicPartition(p.topic(), p.partition()))
                    .toList();
            consumer.assign(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            Map<TopicPartition, OffsetAndMetadata> committed = consumer.committed(Set.copyOf(partitions));
            for (TopicPartition tp : partitions) {
                OffsetAndMetadata c = committed.get(tp);
                if (c == null) {
                    consumer.seekToBeginning(List.of(tp));
                } else {
                    consumer.seek(tp, c.offset());
                }
            }

            int emptyPolls = 0;
            while (!caughtUp(consumer, partitions, end) && emptyPolls < MAX_EMPTY_POLLS) {
                ConsumerRecords<String, String> records = consumer.poll(pollTimeout);
                emptyPolls = records.isEmpty() ? emptyPolls + 1 : 0;
                for (ConsumerRecord<String, String> record : records) {
                    TopicPartition tp = new TopicPartition(record.topic(), record.partition());
                    if (record.offset() >= end.get(tp)) {
                        continue; // arrived after the snapshot
                    }
                    String target = RetryHeaders.get(record.headers(), RetryHeaders.ORIGINAL_TOPIC);
                    ProducerRecord<String, String> out = new ProducerRecord<>(
                            target != null ? target : CardTransactionTopics.MAIN, record.key(), record.value());
                    out.headers().add(RetryHeaders.REPLAYED, RetryHeaders.bytes(record.partition() + "@" + record.offset()));
                    send(out);
                    consumer.commitSync(Map.of(tp, new OffsetAndMetadata(record.offset() + 1)));
                    replayed++;
                    String reason = RetryHeaders.get(record.headers(), RetryHeaders.ERROR_REASON);
                    byReason.merge(reason == null ? "UNKNOWN" : reason, 1, Integer::sum);
                }
            }
        }
        log.info("DLQ replay finished: {} record(s) replayed, by reason {}", replayed, byReason);
        return new Result(replayed, Map.copyOf(byReason));
    }

    private static boolean caughtUp(Consumer<String, String> consumer, List<TopicPartition> partitions,
                                    Map<TopicPartition, Long> end) {
        for (TopicPartition tp : partitions) {
            if (consumer.position(tp) < end.get(tp)) {
                return false;
            }
        }
        return true;
    }

    private void send(ProducerRecord<String, String> out) {
        try {
            kafka.send(out).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during replay", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Replay send to " + out.topic() + " failed", e);
        }
    }
}
