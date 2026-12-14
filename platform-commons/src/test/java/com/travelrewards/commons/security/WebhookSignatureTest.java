package com.travelrewards.commons.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignatureTest {

    static final String SECRET = "whsec_test";
    static final Instant AT = Instant.parse("2026-06-01T00:00:00Z");
    static final Duration FIVE_MIN = Duration.ofMinutes(5);
    static final String BODY = "{\"type\":\"payment.captured\",\"amount_paise\":10000}";

    @Test
    void aSignatureVerifiesForTheSameSecretBodyAndTime() {
        String h = WebhookSignature.sign(SECRET, AT, BODY);
        assertThat(h).startsWith("t=" + AT.getEpochSecond() + ",v1=");
        assertThat(WebhookSignature.verify(SECRET, h, BODY, AT.plusSeconds(10), FIVE_MIN)).isTrue();
    }

    /** Break-it: with the MAC comparison removed, the tampered body verified. */
    @Test
    void aTamperedBodyAWrongSecretOrAForgedMacFail() {
        String h = WebhookSignature.sign(SECRET, AT, BODY);
        assertThat(WebhookSignature.verify(SECRET, h, BODY.replace("10000", "1"), AT, FIVE_MIN)).isFalse();
        assertThat(WebhookSignature.verify("other", h, BODY, AT, FIVE_MIN)).isFalse();
        assertThat(WebhookSignature.verify(SECRET, h.replaceAll("v1=.*", "v1=00"), BODY, AT, FIVE_MIN)).isFalse();
    }

    @Test
    void theTimestampIsSignedSoAReplayOutsideTheToleranceFails() {
        String h = WebhookSignature.sign(SECRET, AT, BODY);
        assertThat(WebhookSignature.verify(SECRET, h, BODY, AT.plus(FIVE_MIN).plusSeconds(1), FIVE_MIN)).isFalse();
        String shifted = h.replace("t=" + AT.getEpochSecond(), "t=" + AT.plusSeconds(600).getEpochSecond());
        assertThat(WebhookSignature.verify(SECRET, shifted, BODY, AT.plusSeconds(600), FIVE_MIN))
                .as("moving t forward breaks the MAC").isFalse();
    }

    @Test
    void malformedHeadersFailInsteadOfThrowing() {
        for (String bad : new String[] {null, "", "v1=abc", "t=1", "t=x,v1=abc", "garbage"}) {
            assertThat(WebhookSignature.verify(SECRET, bad, BODY, AT, FIVE_MIN)).as(String.valueOf(bad)).isFalse();
        }
        assertThat(WebhookSignature.verify("", WebhookSignature.sign(SECRET, AT, BODY), BODY, AT, FIVE_MIN))
                .as("an empty secret never verifies").isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> WebhookSignature.sign("", AT, BODY))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
