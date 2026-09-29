package com.travelrewards.commons.id;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class IdsTest {

    @Test
    void generatedIdHasVersion7AndVariant10() {
        UUID id = Ids.newId();
        assertThat(id.version()).isEqualTo(7);
        // RFC 4122 variant 1 (10xx) -> UUID.variant() reports 2 for this family.
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void idsGeneratedAtLaterInstantsSortAfterEarlierOnes() {
        Clock early = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        Clock later = Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC);

        UUID earlyId = Ids.newId(early);
        UUID laterId = Ids.newId(later);

        assertThat(earlyId.compareTo(laterId)).isLessThan(0);
    }

    @Test
    void idsWithinTheSameMillisecondAreAllDistinct() {
        Clock fixed = Clock.fixed(Instant.parse("2026-01-01T00:00:00.000Z"), ZoneOffset.UTC);
        List<UUID> ids = new ArrayList<>();
        IntStream.range(0, 1000).forEach(i -> ids.add(Ids.newId(fixed)));
        assertThat(ids).doesNotHaveDuplicates();
    }

    @Test
    void batchGeneratedAtIncreasingTimesIsMonotonicNonDecreasing() {
        List<UUID> ids = new ArrayList<>();
        long baseMillis = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
        for (int i = 0; i < 50; i++) {
            Clock c = Clock.fixed(Instant.ofEpochMilli(baseMillis + i * 10L), ZoneOffset.UTC);
            ids.add(Ids.newId(c));
        }
        List<UUID> sorted = new ArrayList<>(ids);
        sorted.sort(UUID::compareTo);
        assertThat(ids).isEqualTo(sorted);
    }
}
