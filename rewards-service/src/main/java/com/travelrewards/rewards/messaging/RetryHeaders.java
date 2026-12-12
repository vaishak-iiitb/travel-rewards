package com.travelrewards.rewards.messaging;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/** Kafka header names used on retry and dead-letter records, plus small read helpers. Values are UTF-8 strings. */
public final class RetryHeaders {

    /** Retry-topic hops so far (absent on the main topic = 0). */
    public static final String ATTEMPTS = "x-attempts";
    /** Epoch millis before which a retry-topic record must not be processed. */
    public static final String NOT_BEFORE = "x-not-before";
    /** The topic the record was first consumed from. Replay sends it back there. */
    public static final String ORIGINAL_TOPIC = "x-original-topic";
    public static final String ORIGINAL_PARTITION = "x-original-partition";
    public static final String ORIGINAL_OFFSET = "x-original-offset";
    /** A {@link FailureKind} name. */
    public static final String ERROR_REASON = "x-error-reason";
    public static final String ERROR_MESSAGE = "x-error-message";
    public static final String STACKTRACE = "x-stacktrace";
    public static final String FAILED_AT = "x-failed-at";
    /** Set by the DLQ replay tool. */
    public static final String REPLAYED = "x-replayed";

    private RetryHeaders() {}

    public static String get(Headers headers, String name) {
        Header header = headers.lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    public static int getInt(Headers headers, String name, int fallback) {
        String value = get(headers, name);
        if (value == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static long getLong(Headers headers, String name, long fallback) {
        String value = get(headers, name);
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static byte[] bytes(Object value) {
        return String.valueOf(value).getBytes(StandardCharsets.UTF_8);
    }
}
