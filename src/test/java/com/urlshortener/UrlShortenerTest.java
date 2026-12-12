package com.urlshortener;

import com.urlshortener.analytics.AsyncClickAnalyticsProcessor;
import com.urlshortener.analytics.ClickEvent;
import com.urlshortener.cache.CacheStats;
import com.urlshortener.cache.LruCache;
import com.urlshortener.exception.DuplicateAliasException;
import com.urlshortener.exception.InvalidUrlException;
import com.urlshortener.exception.LinkUnavailableException;
import com.urlshortener.exception.LinkUnavailableException.Reason;
import com.urlshortener.filter.BloomFilter;
import com.urlshortener.http.UrlShortenerServer;
import com.urlshortener.id.SnowflakeIdGenerator;
import com.urlshortener.loadtest.LoadTester;
import com.urlshortener.model.ShortUrl;
import com.urlshortener.model.UrlStats;
import com.urlshortener.observability.MetricsRegistry;
import com.urlshortener.ratelimit.TokenBucketRateLimiter;
import com.urlshortener.ratelimit.TokenBucketRateLimiter.RateLimitResult;
import com.urlshortener.security.UrlSecurityValidator;
import com.urlshortener.service.UrlShortenerService;
import com.urlshortener.store.CachingUrlRepository;
import com.urlshortener.store.InMemoryUrlRepository;
import com.urlshortener.store.JdbcUrlRepository;
import com.urlshortener.store.ReplicatedShardRepository;
import com.urlshortener.store.ShardedUrlRepository;
import com.urlshortener.store.ShardedUrlRepository.Shard;
import com.urlshortener.store.UrlRepository;
import com.urlshortener.util.Base62;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Comprehensive pure-Java test suite covering every component of the URL shortener.
 */
public class UrlShortenerTest {

    public static void main(String[] args) throws Exception {
        testBase62RoundTrip();
        testLruCacheEvictionAndStats();
        testBloomFilterZeroFalseNegatives();
        testTokenBucketRateLimiter();
        testSecurityValidator();
        testSnowflakeIdGeneratorUniqueness();
        testReplicatedShardFailover();
        testAsyncClickAnalyticsProcessor();
        testShortenResolveCustomAliasAndDelete();
        testExpirationWithDeterministicClock();
        testShardedSqlitePersistenceAndCaching();
        testHttpEndToEndWithAllComponentsAndLoadTester();
        System.out.println("All UrlShortener tests passed!");
    }

    private static void testBase62RoundTrip() {
        assertEquals("0", Base62.encode(0), "Base62 encode(0)");
        long[] ids = {1L, 61L, 62L, 1000L, 123_456_789L};
        for (long id : ids) {
            String encoded = Base62.encode(id);
            long decoded = Base62.decode(encoded);
            assertEquals(id, decoded, "Base62 round-trip for " + id);
        }
        assertThrows(IllegalArgumentException.class, () -> Base62.encode(-1), "Negative ID");
        assertThrows(IllegalArgumentException.class, () -> Base62.decode("bad!"), "Invalid Base62 char");
    }

    private static void testLruCacheEvictionAndStats() {
        LruCache<String, String> cache = new LruCache<>(2);
        cache.put("a", "1");
        cache.put("b", "2");

        assertEquals("1", cache.get("a").orElseThrow(), "Cache hit for a");
        cache.put("c", "3"); // Evicts "b"

        assertTrue(cache.get("b").isEmpty(), "Expected b to be evicted");
        assertEquals("1", cache.get("a").orElseThrow(), "Expected a to remain");
        assertEquals("3", cache.get("c").orElseThrow(), "Expected c to remain");

        CacheStats stats = cache.stats();
        assertEquals(2, stats.size(), "Cache size");
        assertEquals(3L, stats.hits(), "Cache hits");
        assertEquals(1L, stats.misses(), "Cache misses");
        assertEquals(1L, stats.evictions(), "Cache evictions");
    }

    private static void testBloomFilterZeroFalseNegatives() {
        BloomFilter bloom = new BloomFilter(1000, 0.01);
        for (int i = 0; i < 200; i++) {
            bloom.add("code-" + i);
        }
        for (int i = 0; i < 200; i++) {
            assertTrue(bloom.mightContain("code-" + i), "Bloom filter must never produce false negatives");
        }
        int falsePositives = 0;
        for (int i = 1000; i < 2000; i++) {
            if (bloom.mightContain("missing-" + i)) {
                falsePositives++;
            }
        }
        assertTrue(falsePositives < 30, "False positive count too high: " + falsePositives);
    }

    private static void testTokenBucketRateLimiter() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 1.0, clock);

        assertTrue(limiter.tryConsume("1.2.3.4").allowed(), "First request allowed");
        assertTrue(limiter.tryConsume("1.2.3.4").allowed(), "Second request allowed");

        RateLimitResult blocked = limiter.tryConsume("1.2.3.4");
        assertTrue(!blocked.allowed(), "Third request must be rate-limited");
        assertEquals(1L, blocked.retryAfterSeconds(), "Retry-After seconds");

        // Different IP has independent bucket.
        assertTrue(limiter.tryConsume("5.6.7.8").allowed(), "Other client allowed");

        clock.advance(Duration.ofSeconds(1));
        assertTrue(limiter.tryConsume("1.2.3.4").allowed(), "Refilled after 1s");
    }

    private static void testSecurityValidator() {
        UrlSecurityValidator strict = new UrlSecurityValidator(true);
        assertThrows(InvalidUrlException.class, () -> strict.validate("javascript:alert(1)"), "javascript scheme");
        assertThrows(InvalidUrlException.class, () -> strict.validate("https://phishing.test/login"), "blocklist");
        assertThrows(InvalidUrlException.class, () -> strict.validate("http://localhost:8080/admin"), "SSRF localhost");
        assertThrows(InvalidUrlException.class, () -> strict.validate("http://127.0.0.1/secret"), "SSRF loopback");

        UrlSecurityValidator localAllowed = new UrlSecurityValidator(false);
        localAllowed.validate("http://localhost:8080/ok");
    }

    private static void testSnowflakeIdGeneratorUniqueness() throws Exception {
        SnowflakeIdGenerator gen = new SnowflakeIdGenerator(7);
        assertEquals(7, gen.getNodeId(), "Node ID");

        int total = 5000;
        Set<Long> ids = new HashSet<>(total);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Long>> futures = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                futures.add(pool.submit(gen::nextId));
            }
            for (Future<Long> f : futures) {
                long id = f.get();
                assertTrue(id > 0, "Snowflake ID must be positive");
                assertTrue(ids.add(id), "Duplicate Snowflake ID generated: " + id);
            }
        }
        assertEquals(total, ids.size(), "All Snowflake IDs must be unique");
    }

    private static void testReplicatedShardFailover() {
        InMemoryUrlRepository primary = new InMemoryUrlRepository();
        InMemoryUrlRepository healthyReplica = new InMemoryUrlRepository();
        UrlRepository failingReplica = new FailingRepository();

        ReplicatedShardRepository replicated = new ReplicatedShardRepository(
                primary, List.of(failingReplica, healthyReplica));

        ShortUrl item = ShortUrl.create("abc", "https://example.com/ha", Instant.now(), null);
        replicated.save(item);

        // Failing replica marked unhealthy after failed replication write.
        assertEquals(Boolean.FALSE, replicated.replicaHealth().get("replica-0"), "replica-0 unhealthy");
        assertEquals(Boolean.TRUE, replicated.replicaHealth().get("replica-1"), "replica-1 healthy");

        // Reads route to healthy replica-1 without error.
        Optional<ShortUrl> found = replicated.findByCode("abc");
        assertTrue(found.isPresent(), "Should read from healthy replica");
        assertEquals(1L, replicated.replicaReadCount(), "Replica read count");

        // If all replicas fail, read automatically falls back to primary.
        ReplicatedShardRepository primaryFallback = new ReplicatedShardRepository(
                primary, List.of(new FailingRepository()));
        assertTrue(primaryFallback.findByCode("abc").isPresent(), "Should fail over to primary");
        assertEquals(1L, primaryFallback.primaryReadCount(), "Primary failover read count");
    }

    private static void testAsyncClickAnalyticsProcessor() {
        List<Integer> batchSizes = new ArrayList<>();
        AsyncClickAnalyticsProcessor processor = new AsyncClickAnalyticsProcessor(100, batch -> batchSizes.add(batch.size()));
        processor.publish(new ClickEvent("g8", Instant.now(), "curl/8", "https://google.com", "10.0.0.1"));
        processor.publish(new ClickEvent("g8", Instant.now(), "curl/8", "https://github.com", "10.0.0.2"));
        processor.publish(new ClickEvent("g8", Instant.now(), "curl/8", "https://google.com", "10.0.0.3"));
        processor.flushAndClose();

        assertEquals(3L, processor.totalProcessed(), "Processed analytics events");
        assertEquals(0L, processor.totalDropped(), "Dropped analytics events");
        assertEquals(3L, processor.statsFor("g8"), "Clicks for g8");
        assertEquals(List.of("https://google.com", "https://github.com"), processor.topReferrers(2), "Top referrers");
        assertTrue(!batchSizes.isEmpty(), "Batch handler should have received flushed events");
        assertEquals("google.com", ClickEvent.referrerName("https://www.google.com/search?q=x"), "Referrer host");
        assertEquals("direct", ClickEvent.referrerName(null), "Empty referrer is direct");
        assertEquals("mobile", ClickEvent.classifyDevice("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0)"), "Mobile UA");
        assertEquals("bot", ClickEvent.classifyDevice("Googlebot/2.1"), "Bot UA");
    }

    private static void testShortenResolveCustomAliasAndDelete() {
        InMemoryUrlRepository repo = new InMemoryUrlRepository();
        BloomFilter bloom = new BloomFilter(1000, 0.01);
        MetricsRegistry metrics = new MetricsRegistry();
        UrlShortenerService service = new UrlShortenerService(
                repo, Clock.systemUTC(), new UrlSecurityValidator(false), bloom, new SnowflakeIdGenerator(1), null, metrics);

        ShortUrl custom = service.shorten("https://example.com/docs", null, "my-docs", 301);
        assertEquals("my-docs", custom.code(), "Custom code");
        assertEquals(301, custom.redirectCode(), "Redirect code 301");

        assertThrows(DuplicateAliasException.class,
                () -> service.shorten("https://example.com/other", null, "my-docs", 302),
                "Duplicate custom alias");

        var resolved = service.resolveDetailed("my-docs", "1.1.1.1", "JUnit", null);
        assertEquals(301, resolved.redirectCode(), "Resolved 301");
        assertEquals(1L, service.getStats("my-docs").clicks(), "Click count");

        // Bloom filter rejects unknown code before hitting repo.
        assertThrows(LinkUnavailableException.class, () -> service.resolve("never-created"), "Bloom rejection");
        assertEquals(1L, metrics.bloomFilterRejections(), "Bloom rejection metric");

        service.delete("my-docs");
        assertThrows(LinkUnavailableException.class, () -> service.resolve("my-docs"), "Deleted link");
    }

    private static void testExpirationWithDeterministicClock() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        UrlShortenerService service = new UrlShortenerService(new InMemoryUrlRepository(), clock);

        ShortUrl link = service.shorten("https://example.com/temp", Duration.ofSeconds(30));
        assertEquals("https://example.com/temp", service.resolve(link.code()), "Active before expiry");

        clock.advance(Duration.ofSeconds(31));
        LinkUnavailableException ex = assertThrows(
                LinkUnavailableException.class,
                () -> service.resolve(link.code()),
                "Expired link should fail"
        );
        assertEquals(Reason.EXPIRED, ex.getReason(), "Expiration reason");
    }

    private static void testShardedSqlitePersistenceAndCaching() throws IOException {
        Path tempDir = Files.createTempDirectory("urlshortener-shards-");
        try {
            List<ShortUrl> created = new ArrayList<>();
            try (CachingUrlRepository firstRepo = openShardedSqliteRepo(tempDir, 4, 4)) {
                UrlShortenerService firstService = new UrlShortenerService(firstRepo);
                for (int i = 0; i < 24; i++) {
                    created.add(firstService.shorten("https://example.com/item/" + i));
                }
                firstService.resolve(created.get(0).code());
                firstService.resolve(created.get(0).code());

                Map<String, Long> dist = firstRepo.shardCounts();
                assertEquals(4, dist.size(), "Expected 4 shards");
                long nonEmptyShards = dist.values().stream().filter(c -> c > 0).count();
                assertTrue(nonEmptyShards >= 2, "Expected links distributed across multiple shards: " + dist);
                long total = dist.values().stream().mapToLong(Long::longValue).sum();
                assertEquals(24L, total, "Total rows across shards");
            }

            try (CachingUrlRepository reopenedRepo = openShardedSqliteRepo(tempDir, 4, 16)) {
                UrlShortenerService reopenedService = new UrlShortenerService(reopenedRepo);
                String firstCode = created.get(0).code();

                UrlStats statsBefore = reopenedService.getStats(firstCode);
                assertEquals(2L, statsBefore.clicks(), "Persisted clicks in SQLite");
                assertEquals(1L, reopenedRepo.cacheStats().misses(), "Cold read should miss cache");

                reopenedService.resolve(firstCode);
                assertEquals(1L, reopenedRepo.cacheStats().hits(), "Second read should hit cache");
                assertEquals(3L, reopenedService.getStats(firstCode).clicks(), "Updated click count");

                ShortUrl next = reopenedService.shorten("https://example.com/after-restart");
                assertTrue(Base62.decode(next.code()) > Base62.decode(created.getLast().code()),
                        "ID sequence must advance past persisted codes");
            }
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static void testHttpEndToEndWithAllComponentsAndLoadTester() throws Exception {
        Path tempDir = Files.createTempDirectory("urlshortener-http-");
        try (CachingUrlRepository repo = openReplicatedShardedSqliteRepo(tempDir, 4, 100);
             AsyncClickAnalyticsProcessor analytics =
                     new AsyncClickAnalyticsProcessor(repo::recordClickEvents)) {

            BloomFilter bloom = new BloomFilter(10_000, 0.01);
            MetricsRegistry metrics = new MetricsRegistry();
            MutableClock rateClock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
            // High burst for concurrency test, then tested specifically on another client IP or tight burst below.
            TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(100, 50.0, rateClock);

            UrlShortenerService service = new UrlShortenerService(
                    repo, Clock.systemUTC(), new UrlSecurityValidator(false),
                    bloom, new SnowflakeIdGenerator(2), analytics, metrics);

            UrlShortenerServer server = new UrlShortenerServer(
                    0, service, repo, limiter, metrics, bloom, analytics);
            server.start();

            try (HttpClient client = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build()) {
                String base = "http://localhost:" + server.getPort();

                // 0. Web UI served at /
                HttpResponse<String> uiResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, uiResp.statusCode(), "GET / UI status");
                assertTrue(uiResp.headers().firstValue("Content-Type").orElse("").contains("text/html"),
                        "Expected text/html for GET /");
                assertTrue(uiResp.body().contains("Active Links Ledger"), "Expected UI ledger HTML");

                // 0b. Per-link stats page served at /{code}/stats
                HttpResponse<String> statsPageResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/launch/stats")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, statsPageResp.statusCode(), "GET /launch/stats page status");
                assertTrue(statsPageResp.headers().firstValue("Content-Type").orElse("").contains("text/html"),
                        "Expected text/html for stats page");
                assertTrue(statsPageResp.body().contains("Link Statistics"), "Expected stats page HTML");

                // 1. REST POST /api/v1/urls with permanent 301 + custom alias
                HttpResponse<String> createResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/v1/urls"))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"url\":\"https://example.com/v1\",\"customCode\":\"launch\",\"permanent\":true}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(201, createResp.statusCode(), "POST /api/v1/urls status");
                assertTrue(createResp.body().contains("\"redirectCode\":301"), "Expected 301 redirectCode");

                HttpResponse<String> listResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/v1/urls")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, listResp.statusCode(), "GET /api/v1/urls status");
                assertTrue(listResp.body().contains("\"code\":\"launch\""), "Expected launch in GET /api/v1/urls");

                // 2. Duplicate custom alias -> 409 Conflict
                HttpResponse<String> dupResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/v1/urls"))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"url\":\"https://example.com/v2\",\"customCode\":\"launch\"}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(409, dupResp.statusCode(), "Duplicate alias 409");

                // 3. Fire 25 concurrent redirects via Virtual Threads
                try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    List<Future<Integer>> futures = new ArrayList<>();
                    for (int i = 0; i < 25; i++) {
                        futures.add(pool.submit(() -> client.send(
                                HttpRequest.newBuilder(URI.create(base + "/launch")).GET().build(),
                                HttpResponse.BodyHandlers.discarding()).statusCode()));
                    }
                    for (Future<Integer> future : futures) {
                        assertEquals(301, future.get(), "GET /launch redirect status");
                    }
                }

                // 4. Stats + metrics + Prometheus + DELETE
                HttpResponse<String> statsResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/v1/urls/launch/stats")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, statsResp.statusCode(), "GET stats status");
                assertTrue(statsResp.body().contains("\"clicks\":25"), "Expected 25 clicks");

                HttpResponse<String> metricsResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/metrics")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, metricsResp.statusCode(), "GET /metrics status");
                assertTrue(metricsResp.body().contains("\"replication\""), "Expected replication metrics");
                assertTrue(metricsResp.body().contains("\"bloomFilter\""), "Expected bloomFilter metrics");

                HttpResponse<String> promResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/metrics/prometheus")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, promResp.statusCode(), "GET /metrics/prometheus status");
                assertTrue(promResp.body().contains("url_shortener_requests_total"), "Prometheus metric");

                // 5. LoadTester smoke check (30 requests, concurrency 5)
                LoadTester.main(new String[]{base + "/launch", "30", "5"});

                // 5b. Persisted click analytics (async batch -> SQLite -> time series JSON)
                HttpResponse<String> analyticsResp = null;
                for (int attempt = 0; attempt < 50; attempt++) {
                    analyticsResp = client.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/v1/urls/launch/analytics?range=24h")).GET().build(),
                            HttpResponse.BodyHandlers.ofString());
                    if (analyticsResp.body().contains("\"total\":")
                            && !analyticsResp.body().contains("\"total\":0,")) {
                        break;
                    }
                    Thread.sleep(100);
                }
                assertEquals(200, analyticsResp.statusCode(), "GET analytics status");
                assertTrue(analyticsResp.body().contains("\"range\":\"24h\""), "Analytics range echo");
                assertTrue(analyticsResp.body().contains("\"buckets\":["), "Analytics time buckets");
                assertTrue(analyticsResp.body().contains("\"referrers\":["), "Analytics referrers");
                assertTrue(analyticsResp.body().contains("\"devices\":["), "Analytics devices");
                assertTrue(!analyticsResp.body().contains("\"total\":0,"), "Expected persisted click events");

                // 6. Rate limiter triggers 429 after exceeding remaining tokens via X-Forwarded-For IP
                HttpRequest.Builder limitedIpReq = HttpRequest.newBuilder(URI.create(base + "/nonexistent"))
                        .header("X-Forwarded-For", "203.0.113.9")
                        .GET();
                int lastStatus = 200;
                for (int i = 0; i < 105; i++) {
                    lastStatus = client.send(limitedIpReq.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                    if (lastStatus == 429) {
                        break;
                    }
                }
                assertEquals(429, lastStatus, "Expected rate limit 429 after exhausting burst");

                // 7. DELETE /api/v1/urls/{code}
                HttpResponse<Void> delResp = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/v1/urls/launch")).DELETE().build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(204, delResp.statusCode(), "DELETE returns 204");

                HttpResponse<Void> afterDel = client.send(
                        HttpRequest.newBuilder(URI.create(base + "/launch")).GET().build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(404, afterDel.statusCode(), "Deleted link returns 404");
            } finally {
                server.stop();
            }
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static CachingUrlRepository openShardedSqliteRepo(Path dir, int shardCount, int cacheCapacity) {
        List<Shard> shards = new ArrayList<>();
        for (int i = 0; i < shardCount; i++) {
            String name = "shard-" + i;
            shards.add(new Shard(name, JdbcUrlRepository.sqlite(dir.resolve(name + ".db"), name)));
        }
        return new CachingUrlRepository(new ShardedUrlRepository(shards), cacheCapacity);
    }

    private static CachingUrlRepository openReplicatedShardedSqliteRepo(Path dir, int shardCount, int cacheCapacity) {
        List<Shard> shards = new ArrayList<>();
        for (int i = 0; i < shardCount; i++) {
            String name = "shard-" + i;
            JdbcUrlRepository primary = JdbcUrlRepository.sqlite(dir.resolve(name + "-primary.db"), name);
            JdbcUrlRepository replica = JdbcUrlRepository.sqlite(dir.resolve(name + "-replica.db"), name + "-replica");
            shards.add(new Shard(name, new ReplicatedShardRepository(primary, List.of(replica))));
        }
        return new CachingUrlRepository(new ShardedUrlRepository(shards), cacheCapacity);
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(message + " — expected: " + expected + ", actual: " + actual);
        }
    }

    private static <T extends Throwable> T assertThrows(Class<T> type, ThrowingRunnable action, String message) {
        try {
            action.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
            throw new AssertionError(message + " — expected " + type.getSimpleName() + " but got " + t, t);
        }
        throw new AssertionError(message + " — expected " + type.getSimpleName() + " to be thrown");
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class FailingRepository implements UrlRepository {
        @Override
        public long nextId() {
            throw new IllegalStateException("Replica offline");
        }

        @Override
        public void save(ShortUrl shortUrl) {
            throw new IllegalStateException("Replica offline");
        }

        @Override
        public Optional<ShortUrl> findByCode(String code) {
            throw new IllegalStateException("Replica offline");
        }

        @Override
        public void incrementClicks(String code) {
            throw new IllegalStateException("Replica offline");
        }

        @Override
        public Collection<ShortUrl> findAll() {
            throw new IllegalStateException("Replica offline");
        }

        @Override
        public boolean deleteByCode(String code) {
            throw new IllegalStateException("Replica offline");
        }

        @Override
        public int deleteExpired(Instant now) {
            throw new IllegalStateException("Replica offline");
        }
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant initial) {
            this.current = initial;
        }

        private void advance(Duration duration) {
            this.current = this.current.plus(duration);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
