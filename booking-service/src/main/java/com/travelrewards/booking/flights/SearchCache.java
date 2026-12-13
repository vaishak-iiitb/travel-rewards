package com.travelrewards.booking.flights;

import com.fasterxml.jackson.core.type.TypeReference;
import com.travelrewards.booking.flights.FlightSearchRepository.FareRow;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Redis cache-aside for search results (ADR-26). Fails open: if Redis is slow or down, a get is a
 * miss and a put is skipped, so search falls through to Postgres instead of failing. Counted as
 * booking.search.cache{result=hit|miss|error}.
 */
public class SearchCache {

    private static final Logger log = LoggerFactory.getLogger(SearchCache.class);
    private static final TypeReference<List<FareRow>> ROWS = new TypeReference<>() {};

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public SearchCache(StringRedisTemplate redis, ObjectMapper mapper, MeterRegistry meters) {
        this.redis = redis;
        this.mapper = mapper;
        this.meters = meters;
    }

    public Optional<List<FareRow>> get(String key) {
        try {
            String json = redis.opsForValue().get(key);
            if (json == null) {
                count("miss");
                return Optional.empty();
            }
            count("hit");
            return Optional.of(mapper.readValue(json, ROWS));
        } catch (Exception e) {
            count("error");
            log.warn("search cache get failed for {} (serving from the database): {}", key, e.toString());
            return Optional.empty();
        }
    }

    public void put(String key, List<FareRow> rows, Duration ttl) {
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(rows), ttl);
        } catch (Exception e) {
            count("error");
            log.warn("search cache put failed for {}: {}", key, e.toString());
        }
    }

    public void evict(String key) {
        try {
            redis.delete(key);
        } catch (Exception e) {
            count("error");
        }
    }

    private void count(String result) {
        meters.counter("booking.search.cache", "result", result).increment();
    }
}
