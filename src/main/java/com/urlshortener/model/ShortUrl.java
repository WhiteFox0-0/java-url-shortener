package com.urlshortener.model;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Immutable metadata for a shortened URL paired with a thread-safe click counter.
 */
public record ShortUrl(
        String code,
        String originalUrl,
        Instant createdAt,
        Instant expiresAt,
        int redirectCode,
        AtomicLong clicks
) {
    public ShortUrl {
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(originalUrl, "originalUrl must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(clicks, "clicks must not be null");
        if (redirectCode != 301 && redirectCode != 302) {
            throw new IllegalArgumentException("redirectCode must be 301 or 302: " + redirectCode);
        }
    }

    public static ShortUrl create(String code, String originalUrl, Instant createdAt, Instant expiresAt) {
        return create(code, originalUrl, createdAt, expiresAt, 302);
    }

    public static ShortUrl create(
            String code,
            String originalUrl,
            Instant createdAt,
            Instant expiresAt,
            int redirectCode
    ) {
        return new ShortUrl(code, originalUrl, createdAt, expiresAt, redirectCode, new AtomicLong(0));
    }

    public boolean isExpired(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    public long incrementClicks() {
        return clicks.incrementAndGet();
    }

    public UrlStats toStats() {
        return new UrlStats(code, originalUrl, createdAt, expiresAt, redirectCode, clicks.get());
    }
}
