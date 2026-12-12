package com.urlshortener.service;

import com.urlshortener.analytics.AsyncClickAnalyticsProcessor;
import com.urlshortener.analytics.ClickAnalytics;
import com.urlshortener.analytics.ClickEvent;
import com.urlshortener.exception.DuplicateAliasException;
import com.urlshortener.exception.InvalidUrlException;
import com.urlshortener.exception.LinkUnavailableException;
import com.urlshortener.exception.LinkUnavailableException.Reason;
import com.urlshortener.filter.BloomFilter;
import com.urlshortener.id.SnowflakeIdGenerator;
import com.urlshortener.model.ShortUrl;
import com.urlshortener.model.UrlStats;
import com.urlshortener.observability.MetricsRegistry;
import com.urlshortener.security.UrlSecurityValidator;
import com.urlshortener.store.UrlRepository;
import com.urlshortener.util.Base62;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Core URL shortening logic combining security validation, Snowflake/Base62 ID generation,
 * Bloom-filter negative-lookup protection, TTL expiration, and async click analytics.
 */
public class UrlShortenerService {

    public record ResolveResult(String originalUrl, int redirectCode) {
    }

    private static final Pattern CUSTOM_CODE_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{3,32}$");
    private static final Set<String> RESERVED_CODES = Set.of(
            "api", "shorten", "stats", "top", "metrics", "health"
    );
    private static final int MAX_ID_COLLISION_RETRIES = 5;

    private final UrlRepository repository;
    private final Clock clock;
    private final UrlSecurityValidator securityValidator;
    private final BloomFilter bloomFilter;
    private final SnowflakeIdGenerator idGenerator;
    private final AsyncClickAnalyticsProcessor analytics;
    private final MetricsRegistry metrics;

    public UrlShortenerService(UrlRepository repository) {
        this(repository, Clock.systemUTC(), new UrlSecurityValidator(false), null, null, null, null);
    }

    public UrlShortenerService(UrlRepository repository, Clock clock) {
        this(repository, clock, new UrlSecurityValidator(false), null, null, null, null);
    }

    public UrlShortenerService(
            UrlRepository repository,
            Clock clock,
            UrlSecurityValidator securityValidator,
            BloomFilter bloomFilter,
            SnowflakeIdGenerator idGenerator,
            AsyncClickAnalyticsProcessor analytics,
            MetricsRegistry metrics
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.securityValidator = Objects.requireNonNull(securityValidator, "securityValidator must not be null");
        this.bloomFilter = bloomFilter;
        this.idGenerator = idGenerator;
        this.analytics = analytics;
        this.metrics = metrics;
        warmBloomFilter();
    }

    public ShortUrl shorten(String rawUrl) {
        return shorten(rawUrl, null, null, 302);
    }

    public ShortUrl shorten(String rawUrl, Duration ttl) {
        return shorten(rawUrl, ttl, null, 302);
    }

    public ShortUrl shorten(String rawUrl, Duration ttl, String customCode, int redirectCode) {
        String trimmedUrl = rawUrl == null ? null : rawUrl.trim();
        securityValidator.validate(trimmedUrl);

        if (ttl != null && (ttl.isZero() || ttl.isNegative())) {
            throw new InvalidUrlException("TTL must be positive");
        }
        if (redirectCode != 301 && redirectCode != 302) {
            throw new InvalidUrlException("redirectCode must be 301 or 302");
        }

        String code = resolveCode(customCode);
        Instant now = clock.instant();
        Instant expiresAt = ttl != null ? now.plus(ttl) : null;

        ShortUrl shortUrl = ShortUrl.create(code, trimmedUrl, now, expiresAt, redirectCode);
        repository.save(shortUrl);
        if (bloomFilter != null) {
            bloomFilter.add(code);
        }
        return shortUrl;
    }

    public String resolve(String code) {
        return resolveDetailed(code, null, null, null).originalUrl();
    }

    public ResolveResult resolveDetailed(String code, String clientIp, String userAgent, String referer) {
        if (bloomFilter != null && !bloomFilter.mightContain(code)) {
            if (metrics != null) {
                metrics.recordBloomRejection();
            }
            throw new LinkUnavailableException(code, Reason.NOT_FOUND);
        }

        ShortUrl entry = repository.findByCode(code)
                .orElseThrow(() -> new LinkUnavailableException(code, Reason.NOT_FOUND));

        Instant now = clock.instant();
        if (entry.isExpired(now)) {
            repository.deleteByCode(code);
            throw new LinkUnavailableException(code, Reason.EXPIRED);
        }

        repository.incrementClicks(code);
        if (analytics != null) {
            analytics.publish(new ClickEvent(code, now, userAgent, referer, clientIp));
        }
        if (metrics != null) {
            metrics.recordRedirect(entry.redirectCode());
        }
        return new ResolveResult(entry.originalUrl(), entry.redirectCode());
    }

    public UrlStats getStats(String code) {
        return requireActive(code).toStats();
    }

    public ClickAnalytics analytics(String code, String range) {
        ShortUrl entry = requireActive(code);
        Instant now = clock.instant();
        String normalized = range == null ? "24h" : range.trim().toLowerCase(Locale.ROOT);

        Duration window;
        long bucketMillis;
        String label;
        switch (normalized) {
            case "7d" -> {
                window = Duration.ofDays(7);
                bucketMillis = Duration.ofHours(6).toMillis();
                label = "7d";
            }
            case "30d" -> {
                window = Duration.ofDays(30);
                bucketMillis = Duration.ofDays(1).toMillis();
                label = "30d";
            }
            case "all" -> {
                window = Duration.ofDays(90);
                bucketMillis = Duration.ofDays(1).toMillis();
                label = "all";
            }
            default -> {
                window = Duration.ofDays(1);
                bucketMillis = Duration.ofHours(1).toMillis();
                label = "24h";
            }
        }

        Instant since = now.minus(window);
        if ("all".equals(label) && entry.createdAt().isAfter(since)) {
            since = entry.createdAt();
        }
        return repository.clickAnalytics(code, label, since.toEpochMilli(), now.toEpochMilli(), bucketMillis);
    }

    private ShortUrl requireActive(String code) {
        if (bloomFilter != null && !bloomFilter.mightContain(code)) {
            if (metrics != null) {
                metrics.recordBloomRejection();
            }
            throw new LinkUnavailableException(code, Reason.NOT_FOUND);
        }

        ShortUrl entry = repository.findByCode(code)
                .orElseThrow(() -> new LinkUnavailableException(code, Reason.NOT_FOUND));

        if (entry.isExpired(clock.instant())) {
            repository.deleteByCode(code);
            throw new LinkUnavailableException(code, Reason.EXPIRED);
        }
        return entry;
    }

    public void delete(String code) {
        if (bloomFilter != null && !bloomFilter.mightContain(code)) {
            if (metrics != null) {
                metrics.recordBloomRejection();
            }
            throw new LinkUnavailableException(code, Reason.NOT_FOUND);
        }
        if (!repository.deleteByCode(code)) {
            throw new LinkUnavailableException(code, Reason.NOT_FOUND);
        }
    }

    public List<UrlStats> topLinks(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Instant now = clock.instant();
        return repository.findAll().stream()
                .filter(entry -> !entry.isExpired(now))
                .map(ShortUrl::toStats)
                .sorted(Comparator.comparingLong(UrlStats::clicks).reversed()
                        .thenComparing(UrlStats::createdAt))
                .limit(limit)
                .toList();
    }

    public List<UrlStats> listRecent(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Instant now = clock.instant();
        return repository.findAll().stream()
                .filter(entry -> !entry.isExpired(now))
                .map(ShortUrl::toStats)
                .sorted(Comparator.comparing(UrlStats::createdAt).reversed()
                        .thenComparing(UrlStats::code))
                .limit(limit)
                .toList();
    }

    public int cleanupExpired() {
        return repository.deleteExpired(clock.instant());
    }

    private void warmBloomFilter() {
        if (bloomFilter == null) {
            return;
        }
        Instant now = clock.instant();
        for (ShortUrl entry : repository.findAll()) {
            if (!entry.isExpired(now)) {
                bloomFilter.add(entry.code());
            }
        }
    }

    private String resolveCode(String customCode) {
        if (customCode != null && !customCode.isBlank()) {
            String trimmed = customCode.trim();
            if (!CUSTOM_CODE_PATTERN.matcher(trimmed).matches()
                    || RESERVED_CODES.contains(trimmed.toLowerCase())) {
                throw new InvalidUrlException("Invalid or reserved custom code: " + trimmed);
            }
            if (repository.findByCode(trimmed).isPresent()) {
                throw new DuplicateAliasException(trimmed);
            }
            return trimmed;
        }

        for (int attempt = 0; attempt < MAX_ID_COLLISION_RETRIES; attempt++) {
            long id = idGenerator != null ? idGenerator.nextId() : repository.nextId();
            String candidate = Base62.encode(id);
            if (!RESERVED_CODES.contains(candidate.toLowerCase())
                    && repository.findByCode(candidate).isEmpty()) {
                return candidate;
            }
        }
        throw new IllegalStateException("Failed to generate a unique short code after retries");
    }
}
