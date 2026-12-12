package com.urlshortener.cache;

/**
 * Snapshot of LRU cache runtime metrics.
 */
public record CacheStats(
        int capacity,
        int size,
        long hits,
        long misses,
        long evictions,
        double hitRate
) {
}
