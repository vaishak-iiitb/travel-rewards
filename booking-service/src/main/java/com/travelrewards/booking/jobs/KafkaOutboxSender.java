package com.travelrewards.booking.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.travelrewards.commons.outbox.OutboxRow;
import com.travelrewards.commons.outbox.OutboxSender;
import com.travelrewards.events.EventJsonMapper;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Sends an outbox row to Kafka: key = aggregate_id (per-booking ordering; a copy of
 * rewards-service's sender, which booking cannot depend on), value = the stored envelope JSON unchanged, plus an
 * {@code event-id} header and any headers stored on the row. Synchronous:
 * returns only after the broker acknowledges (acks=all, idempotent producer).
 */
public class KafkaOutboxSender implements OutboxSender {

    public static final String EVENT_ID_HEADER = "event-id";

    private final KafkaTemplate<String, String> kafka;

    public KafkaOutboxSender(KafkaTemplate<String, String> kafka) {
        this.kafka = kafka;
    }

    @Override
    public void send(OutboxRow row) throws Exception {
        ProducerRecord<String, String> record = new ProducerRecord<>(row.topic(), row.aggregateId(), row.payloadJson());
        record.headers().add(EVENT_ID_HEADER, row.eventId().toString().getBytes(StandardCharsets.UTF_8));
        JsonNode headers = EventJsonMapper.INSTANCE.readTree(row.headersJson());
        for (Iterator<Map.Entry<String, JsonNode>> it = headers.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> h = it.next();
            record.headers().add(h.getKey(), h.getValue().asText().getBytes(StandardCharsets.UTF_8));
        }
        kafka.send(record).get(10, TimeUnit.SECONDS);
    }
}
