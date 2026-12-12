package com.urlshortener.store;

import com.urlshortener.analytics.ClickAnalytics;
import com.urlshortener.analytics.ClickEvent;
import com.urlshortener.cache.CacheStats;
import com.urlshortener.cache.LruCache;
import com.urlshortener.model.ShortUrl;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Cache-aside + write-through decorator wrapping any UrlRepository with a bounded LRU cache.
 */
public class CachingUrlRepository implements UrlRepository {

    private final UrlRepository delegate;
    private final LruCache<String, ShortUrl> cache;

    public CachingUrlRepository(UrlRepository delegate, int cacheCapacity) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.cache = new LruCache<>(cacheCapacity);
    }

    @Override
    public long nextId() {
        return delegate.nextId();
    }

    @Override
    public void save(ShortUrl shortUrl) {
        delegate.save(shortUrl);
        cache.put(shortUrl.code(), shortUrl);
    }

    @Override
    public Optional<ShortUrl> findByCode(String code) {
        Optional<ShortUrl> cached = cache.get(code);
        if (cached.isPresent()) {
            return cached;
        }
        Optional<ShortUrl> loaded = delegate.findByCode(code);
        loaded.ifPresent(url -> cache.put(code, url));
        return loaded;
    }

    @Override
    public void incrementClicks(String code) {
        cache.peek(code).ifPresent(ShortUrl::incrementClicks);
        delegate.incrementClicks(code);
    }

    @Override
    public void recordClickEvents(List<ClickEvent> events) {
        delegate.recordClickEvents(events);
    }

    @Override
    public ClickAnalytics clickAnalytics(String code, String range,
                                         long sinceMillis, long untilMillis, long bucketMillis) {
        return delegate.clickAnalytics(code, range, sinceMillis, untilMillis, bucketMillis);
    }

    @Override
    public Collection<ShortUrl> findAll() {
        return delegate.findAll();
    }

    @Override
    public boolean deleteByCode(String code) {
        cache.remove(code);
        return delegate.deleteByCode(code);
    }

    @Override
    public int deleteExpired(Instant now) {
        cache.removeIf((code, url) -> url.isExpired(now));
        return delegate.deleteExpired(now);
    }

    @Override
    public long maxNumericId() {
        return delegate.maxNumericId();
    }

    @Override
    public Map<String, Long> shardCounts() {
        return delegate.shardCounts();
    }

    public CacheStats cacheStats() {
        return cache.stats();
    }

    public UrlRepository delegate() {
        return delegate;
    }

    @Override
    public void close() {
        delegate.close();
    }
}
