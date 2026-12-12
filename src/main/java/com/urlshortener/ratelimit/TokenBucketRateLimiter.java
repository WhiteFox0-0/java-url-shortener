package com.urlshortener.ratelimit;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

public final class TokenBucketRateLimiter {
    public record RateLimitResult(boolean allowed, long remainingTokens, long retryAfterSeconds) {
    }

    private final long capacity;
    private final double refillTokensPerSecond;
    private final Clock clock;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(long capacity, double refillTokensPerSecond, Clock clock) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        if (!Double.isFinite(refillTokensPerSecond) || refillTokensPerSecond <= 0.0) {
            throw new IllegalArgumentException("refillTokensPerSecond must be positive and finite");
        }
        this.capacity = capacity;
        this.refillTokensPerSecond = refillTokensPerSecond;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public RateLimitResult tryConsume(String key) {
        Objects.requireNonNull(key, "key");
        Bucket bucket = buckets.computeIfAbsent(key,
                ignored -> new Bucket((double) capacity, clock.millis()));
        synchronized (bucket) {
            long nowMillis = clock.millis();
            bucket.refill(nowMillis);

            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0;
                return new RateLimitResult(true, (long) Math.floor(bucket.tokens), 0);
            }

            double missing = 1.0 - bucket.tokens;
            long retrySeconds = (long) Math.ceil(missing / refillTokensPerSecond);
            return new RateLimitResult(false, 0, Math.max(1L, retrySeconds));
        }
    }

    private final class Bucket {
        private double tokens;
        private long lastRefillMillis;

        private Bucket(double tokens, long lastRefillMillis) {
            this.tokens = tokens;
            this.lastRefillMillis = lastRefillMillis;
        }

        private void refill(long nowMillis) {
            long elapsedMillis = Math.max(0L, nowMillis - lastRefillMillis);
            if (elapsedMillis == 0) {
                return;
            }
            double refilled = elapsedMillis * refillTokensPerSecond / 1000.0;
            tokens = Math.min(capacity, tokens + refilled);
            lastRefillMillis = nowMillis;
        }
    }
}
