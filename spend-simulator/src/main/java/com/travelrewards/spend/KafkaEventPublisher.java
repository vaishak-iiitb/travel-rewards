package com.travelrewards.spend;

import com.travelrewards.events.EventEnvelope;
import com.travelrewards.events.EventJsonMapper;
import java.time.Instant;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Wraps each {@link GeneratedEvent} in an {@link EventEnvelope} and sends it
 * to {@link KafkaTopics#CARD_TRANSACTIONS}, keyed by {@code card_id}
 * (ADR-12: all events for one card share a partition, so AUTHORIZED ->
 * CLEARED -> REFUNDED for the same card are consumed in order even though
 * the engine may have generated them out of order on purpose). {@code acks=all}
 * matches the durability requirement in blueprint 2.2.
 */
public class KafkaEventPublisher implements AutoCloseable {

    private final KafkaProducer<String, String> producer;

    public KafkaEventPublisher(String bootstrapServers) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        this.producer = new KafkaProducer<>(props);
    }

    public void publish(GeneratedEvent event) {
        EventEnvelope<?> envelope = new EventEnvelope<>(
                event.eventId(), event.eventType(), 1, Instant.now(),
                "card_transaction", event.cardId().toString(),
                null, null, "spend-simulator", event.payload());

        String json;
        try {
            json = EventJsonMapper.INSTANCE.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize event " + event.eventId(), e);
        }

        producer.send(new ProducerRecord<>(KafkaTopics.CARD_TRANSACTIONS, event.cardId().toString(), json));
    }

    public void flush() {
        producer.flush();
    }

    @Override
    public void close() {
        producer.close();
    }
}
