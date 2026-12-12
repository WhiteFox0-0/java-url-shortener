package com.urlshortener.model;

import java.time.Instant;

/**
 * Read-only snapshot of a shortened link's metrics.
 */
public record UrlStats(
        String code,
        String originalUrl,
        Instant createdAt,
        Instant expiresAt,
        int redirectCode,
        long clicks
) {
}
