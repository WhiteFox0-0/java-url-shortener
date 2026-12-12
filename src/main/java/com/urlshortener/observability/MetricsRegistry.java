package com.urlshortener.observability;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class MetricsRegistry {

    private static final int DEFAULT_WINDOW_CAPACITY = 10_000;

    private final AtomicLong totalRequests = new AtomicLong();
    private final ConcurrentHashMap<Integer, AtomicLong> statusCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, AtomicLong> redirectCounts = new ConcurrentHashMap<>();
    private final AtomicLong bloomFilterRejections = new AtomicLong();
    private final AtomicLong rateLimitRejections = new AtomicLong();

    private final double[] latencyWindow;
    private final Object windowLock = new Object();
    private int windowIndex;
    private int windowSize;

    public MetricsRegistry() {
        this(DEFAULT_WINDOW_CAPACITY);
    }

    public MetricsRegistry(int windowCapacity) {
        if (windowCapacity < 1) {
            throw new IllegalArgumentException("windowCapacity must be positive");
        }
        this.latencyWindow = new double[windowCapacity];
    }

    public void recordRequest(int status, double latencyMs) {
        totalRequests.incrementAndGet();
        statusCounts.computeIfAbsent(status, key -> new AtomicLong()).incrementAndGet();
        synchronized (windowLock) {
            latencyWindow[windowIndex] = latencyMs;
            windowIndex = (windowIndex + 1) % latencyWindow.length;
            if (windowSize < latencyWindow.length) {
                windowSize++;
            }
        }
    }

    public void recordBloomRejection() {
        bloomFilterRejections.incrementAndGet();
    }

    public void recordRateLimitRejection() {
        rateLimitRejections.incrementAndGet();
    }

    public void recordRedirect(int statusCode) {
        redirectCounts.computeIfAbsent(statusCode, key -> new AtomicLong()).incrementAndGet();
    }

    public double percentileMs(double p) {
        if (p < 0.0 || p > 100.0) {
            throw new IllegalArgumentException("percentile must be between 0 and 100");
        }
        double[] snapshot;
        synchronized (windowLock) {
            snapshot = Arrays.copyOf(latencyWindow, windowSize);
        }
        if (snapshot.length == 0) {
            return 0.0;
        }
        Arrays.sort(snapshot);
        int rank = (int) Math.ceil(p / 100.0 * snapshot.length);
        if (rank < 1) {
            rank = 1;
        }
        if (rank > snapshot.length) {
            rank = snapshot.length;
        }
        return snapshot[rank - 1];
    }

    public String toPrometheusText(String extraMetrics) {
        StringBuilder out = new StringBuilder(1024);
        out.append("# HELP url_shortener_requests_total Total HTTP requests observed\n");
        out.append("# TYPE url_shortener_requests_total counter\n");
        out.append("url_shortener_requests_total ").append(totalRequests.get()).append('\n');

        out.append("# HELP url_shortener_responses_total Responses by HTTP status code\n");
        out.append("# TYPE url_shortener_responses_total counter\n");
        for (Map.Entry<Integer, Long> entry : statusSnapshot().entrySet()) {
            out.append("url_shortener_responses_total{status=\"")
                    .append(entry.getKey())
                    .append("\"} ")
                    .append(entry.getValue())
                    .append('\n');
        }

        out.append("# HELP url_shortener_redirects_total Redirects by chosen status code\n");
        out.append("# TYPE url_shortener_redirects_total counter\n");
        for (Map.Entry<Integer, Long> entry : redirectSnapshot().entrySet()) {
            out.append("url_shortener_redirects_total{status=\"")
                    .append(entry.getKey())
                    .append("\"} ")
                    .append(entry.getValue())
                    .append('\n');
        }

        out.append("# HELP url_shortener_bloom_filter_rejections_total Requests rejected by the Bloom filter\n");
        out.append("# TYPE url_shortener_bloom_filter_rejections_total counter\n");
        out.append("url_shortener_bloom_filter_rejections_total ")
                .append(bloomFilterRejections.get())
                .append('\n');

        out.append("# HELP url_shortener_rate_limit_rejections_total Requests rejected by rate limiting\n");
        out.append("# TYPE url_shortener_rate_limit_rejections_total counter\n");
        out.append("url_shortener_rate_limit_rejections_total ")
                .append(rateLimitRejections.get())
                .append('\n');

        out.append("# HELP url_shortener_request_latency_ms Request latency quantiles in milliseconds\n");
        out.append("# TYPE url_shortener_request_latency_ms gauge\n");
        out.append(quantileLine(0.50));
        out.append(quantileLine(0.95));
        out.append(quantileLine(0.99));

        if (extraMetrics != null && !extraMetrics.isBlank()) {
            out.append(extraMetrics);
            if (!extraMetrics.endsWith("\n")) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    public String toJsonSummary() {
        StringBuilder json = new StringBuilder(512);
        json.append('{');
        json.append("\"totalRequests\":").append(totalRequests.get()).append(',');
        json.append("\"latencyWindowSize\":").append(windowSize()).append(',');
        json.append("\"p50Ms\":").append(number(percentileMs(50.0))).append(',');
        json.append("\"p95Ms\":").append(number(percentileMs(95.0))).append(',');
        json.append("\"p99Ms\":").append(number(percentileMs(99.0))).append(',');
        json.append("\"bloomFilterRejections\":").append(bloomFilterRejections.get()).append(',');
        json.append("\"rateLimitRejections\":").append(rateLimitRejections.get()).append(',');
        json.append("\"statusCounts\":").append(jsonCounts(statusSnapshot())).append(',');
        json.append("\"redirectCounts\":").append(jsonCounts(redirectSnapshot()));
        json.append('}');
        return json.toString();
    }

    public long totalRequests() {
        return totalRequests.get();
    }

    public Map<Integer, Long> statusCounts() {
        return statusSnapshot();
    }

    public Map<Integer, Long> redirectCounts() {
        return redirectSnapshot();
    }

    public long bloomFilterRejections() {
        return bloomFilterRejections.get();
    }

    public long rateLimitRejections() {
        return rateLimitRejections.get();
    }

    public int windowSize() {
        synchronized (windowLock) {
            return windowSize;
        }
    }

    private String quantileLine(double quantile) {
        return String.format(Locale.ROOT,
                "url_shortener_request_latency_ms{quantile=\"%.2f\"} %.3f%n",
                quantile, percentileMs(quantile * 100.0));
    }

    private static String number(double value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    private Map<Integer, Long> statusSnapshot() {
        Map<Integer, Long> snapshot = new TreeMap<>();
        statusCounts.forEach((status, count) -> snapshot.put(status, count.get()));
        return snapshot;
    }

    private Map<Integer, Long> redirectSnapshot() {
        Map<Integer, Long> snapshot = new TreeMap<>();
        redirectCounts.forEach((status, count) -> snapshot.put(status, count.get()));
        return snapshot;
    }

    private static String jsonCounts(Map<Integer, Long> counts) {
        StringBuilder json = new StringBuilder();
        json.append('{');
        boolean first = true;
        for (Map.Entry<Integer, Long> entry : counts.entrySet()) {
            if (!first) {
                json.append(',');
            }
            json.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
            first = false;
        }
        json.append('}');
        return json.toString();
    }
}
