package com.urlshortener.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.urlshortener.analytics.AsyncClickAnalyticsProcessor;
import com.urlshortener.analytics.ClickAnalytics;
import com.urlshortener.cache.CacheStats;
import com.urlshortener.exception.DuplicateAliasException;
import com.urlshortener.exception.InvalidUrlException;
import com.urlshortener.exception.LinkUnavailableException;
import com.urlshortener.exception.LinkUnavailableException.Reason;
import com.urlshortener.filter.BloomFilter;
import com.urlshortener.model.ShortUrl;
import com.urlshortener.model.UrlStats;
import com.urlshortener.observability.MetricsRegistry;
import com.urlshortener.ratelimit.TokenBucketRateLimiter;
import com.urlshortener.ratelimit.TokenBucketRateLimiter.RateLimitResult;
import com.urlshortener.service.UrlShortenerService;
import com.urlshortener.service.UrlShortenerService.ResolveResult;
import com.urlshortener.store.CachingUrlRepository;
import com.urlshortener.store.ReplicatedShardRepository;
import com.urlshortener.store.ShardedUrlRepository;
import com.urlshortener.store.UrlRepository;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JDK HTTP server powered by Java 21 virtual threads with rate limiting,
 * REST API endpoints, 301/302 redirects, Prometheus/JSON metrics, and shard/cache observability.
 */
public class UrlShortenerServer {

    private static final Pattern JSON_URL_PATTERN = Pattern.compile("\"url\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern JSON_CUSTOM_CODE_PATTERN = Pattern.compile("\"customCode\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern JSON_TTL_PATTERN = Pattern.compile("\"ttlSeconds\"\\s*:\\s*(-?\\d+)");
    private static final Pattern JSON_REDIRECT_CODE_PATTERN = Pattern.compile("\"redirectCode\"\\s*:\\s*(\\d+)");
    private static final Pattern JSON_PERMANENT_PATTERN = Pattern.compile("\"permanent\"\\s*:\\s*(true|false)");

    private final HttpServer server;
    private final ExecutorService executor;
    private final UrlShortenerService service;
    private final UrlRepository repository;
    private final TokenBucketRateLimiter rateLimiter;
    private final MetricsRegistry metrics;
    private final BloomFilter bloomFilter;
    private final AsyncClickAnalyticsProcessor analytics;

    public UrlShortenerServer(int port, UrlShortenerService service, UrlRepository repository) throws IOException {
        this(port, service, repository, null, new MetricsRegistry(), null, null);
    }

    public UrlShortenerServer(
            int port,
            UrlShortenerService service,
            UrlRepository repository,
            TokenBucketRateLimiter rateLimiter,
            MetricsRegistry metrics,
            BloomFilter bloomFilter,
            AsyncClickAnalyticsProcessor analytics
    ) throws IOException {
        this.service = Objects.requireNonNull(service, "service must not be null");
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.rateLimiter = rateLimiter;
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.bloomFilter = bloomFilter;
        this.analytics = analytics;
        this.server = HttpServer.create(new InetSocketAddress(port), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(this.executor);
        registerRoutes();
    }

    private void registerRoutes() {
        server.createContext("/health", exchange -> observe(exchange, false, ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                return sendJson(ex, 405, errorJson("Method not allowed"));
            }
            return sendJson(ex, 200, "{\"status\":\"ok\"}");
        }));

        server.createContext("/metrics/prometheus", exchange -> observe(exchange, false, ex -> {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                return sendJson(ex, 405, errorJson("Method not allowed"));
            }
            String body = metrics.toPrometheusText(buildExtraPrometheusMetrics());
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
            return 200;
        }));

        server.createContext("/metrics", exchange -> observe(exchange, false, this::handleMetrics));
        server.createContext("/shorten", exchange -> observe(exchange, true, this::handleShorten));
        server.createContext("/stats/", exchange -> observe(exchange, true, this::handleStats));
        server.createContext("/top", exchange -> observe(exchange, true, this::handleTop));
        server.createContext("/api/v1/urls", exchange -> observe(exchange, true, this::handleApiUrls));
        server.createContext("/assets/icon.svg", exchange -> observe(exchange, false, this::handleIcon));
        server.createContext("/favicon.ico", exchange -> observe(exchange, false, ex -> {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return 204;
        }));
        server.createContext("/", exchange -> observe(exchange, true, this::handleRedirect));
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
        executor.close();
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    @FunctionalInterface
    private interface MeasuredHandler {
        int handle(HttpExchange exchange) throws IOException;
    }

    private void observe(HttpExchange exchange, boolean applyRateLimit, MeasuredHandler handler) throws IOException {
        long startNanos = System.nanoTime();
        int status = 500;
        try {
            if (applyRateLimit && rateLimiter != null) {
                RateLimitResult limit = rateLimiter.tryConsume(clientIp(exchange));
                exchange.getResponseHeaders().set("X-RateLimit-Remaining", Long.toString(limit.remainingTokens()));
                if (!limit.allowed()) {
                    metrics.recordRateLimitRejection();
                    exchange.getResponseHeaders().set("Retry-After", Long.toString(limit.retryAfterSeconds()));
                    status = sendJson(exchange, 429, errorJson("Rate limit exceeded"));
                    return;
                }
            }
            status = handler.handle(exchange);
        } catch (Exception e) {
            status = sendJson(exchange, 500, errorJson("Internal server error"));
        } finally {
            double latencyMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            metrics.recordRequest(status, latencyMs);
        }
    }

    private int handleApiUrls(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);

        if ("/api/v1/urls".equals(path) || "/api/v1/urls/".equals(path)) {
            if ("POST".equals(method)) {
                return handleShorten(exchange);
            }
            if ("GET".equals(method)) {
                return sendStatsList(exchange, service.listRecent(100));
            }
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }

        String rest = path.substring("/api/v1/urls/".length());
        if ("top".equals(rest)) {
            if ("GET".equals(method)) {
                return handleTop(exchange);
            }
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }

        if (rest.endsWith("/stats")) {
            if (!"GET".equals(method)) {
                return sendJson(exchange, 405, errorJson("Method not allowed"));
            }
            String code = rest.substring(0, rest.length() - "/stats".length());
            return respondStats(exchange, code);
        }

        if (rest.endsWith("/analytics")) {
            if (!"GET".equals(method)) {
                return sendJson(exchange, 405, errorJson("Method not allowed"));
            }
            String code = rest.substring(0, rest.length() - "/analytics".length());
            return respondAnalytics(exchange, code);
        }

        if (!rest.isBlank() && !rest.contains("/")) {
            if ("DELETE".equals(method)) {
                return handleDelete(exchange, rest);
            }
            if ("GET".equals(method)) {
                return respondStats(exchange, rest);
            }
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }

        return sendJson(exchange, 404, errorJson("Route not found"));
    }

    private int handleShorten(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }
        String body = readBody(exchange.getRequestBody()).trim();
        if (body.isEmpty()) {
            return sendJson(exchange, 400, errorJson("Request body must contain a URL or JSON {\"url\": \"...\"}"));
        }

        try {
            String url = extractUrl(body);
            Duration ttl = extractTtl(body);
            String customCode = extractCustomCode(body);
            int redirectCode = extractRedirectCode(body);

            ShortUrl created = service.shorten(url, ttl, customCode, redirectCode);
            String baseUrl = resolveBaseUrl(exchange);

            String responseJson = String.format(
                    "{\"code\":\"%s\",\"shortUrl\":\"%s/%s\",\"originalUrl\":\"%s\",\"redirectCode\":%d,\"expiresAt\":%s}",
                    escapeJson(created.code()),
                    escapeJson(baseUrl),
                    escapeJson(created.code()),
                    escapeJson(created.originalUrl()),
                    created.redirectCode(),
                    created.expiresAt() != null ? "\"" + created.expiresAt() + "\"" : "null"
            );
            return sendJson(exchange, 201, responseJson);
        } catch (DuplicateAliasException e) {
            return sendJson(exchange, 409, errorJson(e.getMessage()));
        } catch (InvalidUrlException e) {
            return sendJson(exchange, 400, errorJson(e.getMessage()));
        }
    }

    private int handleStats(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }
        String path = exchange.getRequestURI().getPath();
        String code = path.substring("/stats/".length());
        return respondStats(exchange, code);
    }

    private int respondAnalytics(HttpExchange exchange, String code) throws IOException {
        if (code.isBlank() || code.contains("/")) {
            return sendJson(exchange, 400, errorJson("Invalid short code"));
        }
        String range = queryParam(exchange, "range", "24h");
        try {
            return sendJson(exchange, 200, analyticsToJson(service.analytics(code, range)));
        } catch (LinkUnavailableException e) {
            int status = e.getReason() == Reason.EXPIRED ? 410 : 404;
            return sendJson(exchange, status, errorJson(e.getMessage()));
        }
    }

    private static String analyticsToJson(ClickAnalytics analytics) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"code\":\"").append(escapeJson(analytics.code())).append('"')
                .append(",\"range\":\"").append(escapeJson(analytics.range())).append('"')
                .append(",\"since\":\"").append(analytics.since()).append('"')
                .append(",\"until\":\"").append(analytics.until()).append('"')
                .append(",\"total\":").append(analytics.total())
                .append(",\"buckets\":[");
        for (int i = 0; i < analytics.buckets().size(); i++) {
            ClickAnalytics.Bucket bucket = analytics.buckets().get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"start\":\"").append(bucket.start())
                    .append("\",\"label\":\"").append(escapeJson(bucket.label()))
                    .append("\",\"clicks\":").append(bucket.clicks()).append('}');
        }
        sb.append("],\"referrers\":[");
        appendTallies(sb, analytics.referrers());
        sb.append("],\"devices\":[");
        appendTallies(sb, analytics.devices());
        sb.append("]}");
        return sb.toString();
    }

    private static void appendTallies(StringBuilder sb, java.util.List<ClickAnalytics.Tally> tallies) {
        for (int i = 0; i < tallies.size(); i++) {
            ClickAnalytics.Tally tally = tallies.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":\"").append(escapeJson(tally.name()))
                    .append("\",\"clicks\":").append(tally.clicks()).append('}');
        }
    }

    private static String queryParam(HttpExchange exchange, String name, String fallback) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) {
            return fallback;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return URLDecoder.decode(pair.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        return fallback;
    }

    private int respondStats(HttpExchange exchange, String code) throws IOException {
        if (code.isBlank() || code.contains("/")) {
            return sendJson(exchange, 400, errorJson("Invalid short code"));
        }
        try {
            UrlStats stats = service.getStats(code);
            return sendJson(exchange, 200, statsToJson(stats));
        } catch (LinkUnavailableException e) {
            int status = e.getReason() == Reason.EXPIRED ? 410 : 404;
            return sendJson(exchange, status, errorJson(e.getMessage()));
        }
    }

    private int handleDelete(HttpExchange exchange, String code) throws IOException {
        try {
            service.delete(code);
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return 204;
        } catch (LinkUnavailableException e) {
            return sendJson(exchange, 404, errorJson(e.getMessage()));
        }
    }

    private int handleTop(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }
        return sendStatsList(exchange, service.topLinks(10));
    }

    private int sendStatsList(HttpExchange exchange, List<UrlStats> list) throws IOException {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(statsToJson(list.get(i)));
        }
        sb.append(']');
        return sendJson(exchange, 200, sb.toString());
    }

    private int handleMetrics(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }
        StringBuilder shardsJson = new StringBuilder("{");
        int i = 0;
        for (Map.Entry<String, Long> entry : repository.shardCounts().entrySet()) {
            if (i++ > 0) {
                shardsJson.append(',');
            }
            shardsJson.append('"').append(escapeJson(entry.getKey())).append("\":").append(entry.getValue());
        }
        shardsJson.append('}');

        String cacheJson = "null";
        UrlRepository inner = repository;
        if (repository instanceof CachingUrlRepository cachingRepo) {
            CacheStats stats = cachingRepo.cacheStats();
            cacheJson = String.format(
                    Locale.ROOT,
                    "{\"capacity\":%d,\"size\":%d,\"hits\":%d,\"misses\":%d,\"evictions\":%d,\"hitRate\":%.4f}",
                    stats.capacity(),
                    stats.size(),
                    stats.hits(),
                    stats.misses(),
                    stats.evictions(),
                    stats.hitRate()
            );
        }

        String bloomJson = "null";
        if (bloomFilter != null) {
            bloomJson = String.format(
                    Locale.ROOT,
                    "{\"bitSize\":%d,\"hashCount\":%d,\"itemCount\":%d,\"estimatedFpp\":%.6f}",
                    bloomFilter.bitSize(),
                    bloomFilter.hashCount(),
                    bloomFilter.itemCount(),
                    bloomFilter.estimatedFalsePositiveRate()
            );
        }

        String analyticsJson = "null";
        if (analytics != null) {
            analyticsJson = String.format(
                    "{\"processed\":%d,\"dropped\":%d}",
                    analytics.totalProcessed(),
                    analytics.totalDropped()
            );
        }

        String replicationJson = buildReplicationJson(inner);
        String json = String.format(
                "{\"http\":%s,\"cache\":%s,\"bloomFilter\":%s,\"analytics\":%s,\"shards\":%s,\"replication\":%s}",
                metrics.toJsonSummary(),
                cacheJson,
                bloomJson,
                analyticsJson,
                shardsJson,
                replicationJson
        );
        return sendJson(exchange, 200, json);
    }

    private int handleRedirect(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }
        String path = exchange.getRequestURI().getPath();
        if ("/".equals(path) || path.isEmpty()) {
            return serveUiHtml(exchange);
        }
        String code = path.substring(1);
        if (code.endsWith("/stats") && !code.substring(0, code.length() - "/stats".length()).contains("/")) {
            return serveStatsPage(exchange);
        }
        if (code.contains("/")) {
            return sendJson(exchange, 404, errorJson("Route not found"));
        }
        try {
            String ip = clientIp(exchange);
            String ua = exchange.getRequestHeaders().getFirst("User-Agent");
            String referer = exchange.getRequestHeaders().getFirst("Referer");
            ResolveResult resolved = service.resolveDetailed(code, ip, ua, referer);

            exchange.getResponseHeaders().set("Location", resolved.originalUrl());
            if (resolved.redirectCode() == 301) {
                exchange.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
            } else {
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
            }
            exchange.sendResponseHeaders(resolved.redirectCode(), -1);
            exchange.close();
            return resolved.redirectCode();
        } catch (LinkUnavailableException e) {
            int status = e.getReason() == Reason.EXPIRED ? 410 : 404;
            return sendJson(exchange, status, errorJson(e.getMessage()));
        }
    }

    private int handleIcon(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            return sendJson(exchange, 405, errorJson("Method not allowed"));
        }
        byte[] bytes = loadAssetBytes("assets/icon.svg", "/assets/icon.svg");
        if (bytes == null) {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
            return 404;
        }
        exchange.getResponseHeaders().set("Content-Type", "image/svg+xml; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        return 200;
    }

    private int serveUiHtml(HttpExchange exchange) throws IOException {
        byte[] html = loadAssetBytes("src/main/resources/web/index.html", "/web/index.html");
        if (html == null) {
            return sendJson(exchange, 200,
                    "{\"service\":\"url-shortener\",\"endpoints\":[\"POST /api/v1/urls\",\"POST /shorten\",\"GET /{code}\",\"GET /api/v1/urls/{code}/stats\",\"GET /api/v1/urls/{code}/analytics\",\"DELETE /api/v1/urls/{code}\",\"GET /api/v1/urls/top\",\"GET /metrics\",\"GET /metrics/prometheus\",\"GET /health\"]}");
        }
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, html.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(html);
        }
        return 200;
    }

    private int serveStatsPage(HttpExchange exchange) throws IOException {
        byte[] html = loadAssetBytes("src/main/resources/web/stats.html", "/web/stats.html");
        if (html == null) {
            return serveUiHtml(exchange);
        }
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, html.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(html);
        }
        return 200;
    }

    private static byte[] loadAssetBytes(String filePath, String resourcePath) throws IOException {
        Path path = Path.of(filePath);
        if (Files.isRegularFile(path)) {
            return Files.readAllBytes(path);
        }
        try (InputStream in = UrlShortenerServer.class.getResourceAsStream(resourcePath)) {
            return in != null ? in.readAllBytes() : null;
        }
    }

    private String buildReplicationJson(UrlRepository repo) {
        if (!(repo instanceof CachingUrlRepository) && !(repo instanceof ShardedUrlRepository)) {
            return "null";
        }
        ShardedUrlRepository sharded = unwrapSharded(repo);
        if (sharded == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("{");
        int count = 0;
        for (ShardedUrlRepository.Shard shard : sharded.shards()) {
            if (shard.repository() instanceof ReplicatedShardRepository rep) {
                if (count++ > 0) {
                    sb.append(',');
                }
                sb.append('"').append(escapeJson(shard.name())).append("\":{")
                        .append("\"primaryReads\":").append(rep.primaryReadCount()).append(',')
                        .append("\"replicaReads\":").append(rep.replicaReadCount()).append(',')
                        .append("\"healthyReplicas\":").append(rep.replicaHealth().values().stream().filter(Boolean::booleanValue).count())
                        .append('}');
            }
        }
        sb.append('}');
        return count == 0 ? "null" : sb.toString();
    }

    private static ShardedUrlRepository unwrapSharded(UrlRepository repo) {
        UrlRepository current = repo;
        while (current instanceof CachingUrlRepository caching) {
            current = caching.delegate();
        }
        return current instanceof ShardedUrlRepository sharded ? sharded : null;
    }

    private String buildExtraPrometheusMetrics() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> entry : repository.shardCounts().entrySet()) {
            sb.append("url_shortener_shard_urls{shard=\"")
                    .append(escapeJson(entry.getKey()))
                    .append("\"} ")
                    .append(entry.getValue())
                    .append('\n');
        }
        if (repository instanceof CachingUrlRepository cachingRepo) {
            CacheStats cs = cachingRepo.cacheStats();
            sb.append("url_shortener_cache_hits_total ").append(cs.hits()).append('\n');
            sb.append("url_shortener_cache_misses_total ").append(cs.misses()).append('\n');
            sb.append("url_shortener_cache_evictions_total ").append(cs.evictions()).append('\n');
            sb.append("url_shortener_cache_size ").append(cs.size()).append('\n');
        }
        if (analytics != null) {
            sb.append("url_shortener_analytics_processed_total ").append(analytics.totalProcessed()).append('\n');
            sb.append("url_shortener_analytics_dropped_total ").append(analytics.totalDropped()).append('\n');
        }
        return sb.toString();
    }

    private static String extractUrl(String body) {
        if (body.startsWith("{")) {
            Matcher matcher = JSON_URL_PATTERN.matcher(body);
            if (!matcher.find()) {
                throw new InvalidUrlException("JSON body must contain a string \"url\" field");
            }
            return matcher.group(1);
        }
        return body;
    }

    private static String extractCustomCode(String body) {
        if (!body.startsWith("{")) {
            return null;
        }
        Matcher matcher = JSON_CUSTOM_CODE_PATTERN.matcher(body);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static int extractRedirectCode(String body) {
        if (!body.startsWith("{")) {
            return 302;
        }
        Matcher codeMatcher = JSON_REDIRECT_CODE_PATTERN.matcher(body);
        if (codeMatcher.find()) {
            return Integer.parseInt(codeMatcher.group(1));
        }
        Matcher permMatcher = JSON_PERMANENT_PATTERN.matcher(body);
        if (permMatcher.find() && "true".equals(permMatcher.group(1))) {
            return 301;
        }
        return 302;
    }

    private static Duration extractTtl(String body) {
        if (!body.startsWith("{")) {
            return null;
        }
        Matcher matcher = JSON_TTL_PATTERN.matcher(body);
        if (!matcher.find()) {
            return null;
        }
        long seconds = Long.parseLong(matcher.group(1));
        return Duration.ofSeconds(seconds);
    }

    private static String clientIp(HttpExchange exchange) {
        String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma >= 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        InetSocketAddress remote = exchange.getRemoteAddress();
        if (remote != null && remote.getAddress() != null) {
            return remote.getAddress().getHostAddress();
        }
        return "unknown";
    }

    private String resolveBaseUrl(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host != null && !host.isBlank()) {
            return "http://" + host;
        }
        return "http://localhost:" + getPort();
    }

    private static String readBody(InputStream in) throws IOException {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static int sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        return status;
    }

    private String statsToJson(UrlStats stats) {
        long asyncClicks = analytics != null ? analytics.statsFor(stats.code()) : stats.clicks();
        return String.format(
                "{\"code\":\"%s\",\"originalUrl\":\"%s\",\"redirectCode\":%d,\"clicks\":%d,\"asyncClicks\":%d,\"createdAt\":\"%s\",\"expiresAt\":%s}",
                escapeJson(stats.code()),
                escapeJson(stats.originalUrl()),
                stats.redirectCode(),
                stats.clicks(),
                asyncClicks,
                stats.createdAt(),
                stats.expiresAt() != null ? "\"" + stats.expiresAt() + "\"" : "null"
        );
    }

    private static String errorJson(String message) {
        return "{\"error\":\"" + escapeJson(message != null ? message : "Unknown error") + "\"}";
    }

    private static String escapeJson(String value) {
        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }
}
