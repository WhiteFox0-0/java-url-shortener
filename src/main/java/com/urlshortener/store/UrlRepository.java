package com.urlshortener.store;

import com.urlshortener.analytics.ClickAnalytics;
import com.urlshortener.analytics.ClickEvent;
import com.urlshortener.model.ShortUrl;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Storage abstraction for shortened URLs so caching, sharding, and DB backends compose cleanly.
 */
public interface UrlRepository extends AutoCloseable {

    long nextId();

    void save(ShortUrl shortUrl);

    Optional<ShortUrl> findByCode(String code);

    void incrementClicks(String code);

    Collection<ShortUrl> findAll();

    boolean deleteByCode(String code);

    int deleteExpired(Instant now);

    default void recordClickEvents(List<ClickEvent> events) {
    }

    default ClickAnalytics clickAnalytics(String code, String range,
                                          long sinceMillis, long untilMillis, long bucketMillis) {
        return ClickAnalytics.empty(code, range, Instant.ofEpochMilli(sinceMillis), Instant.ofEpochMilli(untilMillis));
    }

    default long maxNumericId() {
        return 0L;
    }

    default Map<String, Long> shardCounts() {
        return Map.of("default", (long) findAll().size());
    }

    @Override
    default void close() {
    }
}
