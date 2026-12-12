package com.urlshortener.analytics;

import java.time.Instant;
import java.util.List;

/**
 * Read model for per-link click analytics: time series plus referrer and device breakdowns.
 */
public record ClickAnalytics(
        String code,
        String range,
        Instant since,
        Instant until,
        long total,
        List<Bucket> buckets,
        List<Tally> referrers,
        List<Tally> devices
) {

    public record Bucket(Instant start, String label, long clicks) {
    }

    public record Tally(String name, long clicks) {
    }

    public static ClickAnalytics empty(String code, String range, Instant since, Instant until) {
        return new ClickAnalytics(code, range, since, until, 0L, List.of(), List.of(), List.of());
    }
}
