package com.urlshortener;

import com.urlshortener.analytics.AsyncClickAnalyticsProcessor;
import com.urlshortener.filter.BloomFilter;
import com.urlshortener.http.UrlShortenerServer;
import com.urlshortener.id.SnowflakeIdGenerator;
import com.urlshortener.observability.MetricsRegistry;
import com.urlshortener.ratelimit.TokenBucketRateLimiter;
import com.urlshortener.security.UrlSecurityValidator;
import com.urlshortener.service.UrlShortenerService;
import com.urlshortener.store.CachingUrlRepository;
import com.urlshortener.store.JdbcUrlRepository;
import com.urlshortener.store.ReplicatedShardRepository;
import com.urlshortener.store.ShardedUrlRepository;
import com.urlshortener.store.ShardedUrlRepository.Shard;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Application entry point: initializes N primary+replica SQLite DB shards behind consistent hashing,
 * an LRU cache, Bloom filter, Snowflake ID generator, rate limiter, async click analytics, and metrics.
 */
public class Main {

    private static final int DEFAULT_PORT = 8080;
    private static final int DEFAULT_SHARDS = 4;
    private static final int DEFAULT_CACHE_CAPACITY = 10_000;
    private static final Path DEFAULT_SHARD_DIR = Path.of("data", "shards");

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : DEFAULT_PORT;
        int shardCount = args.length > 1 ? Integer.parseInt(args[1]) : DEFAULT_SHARDS;
        int cacheCapacity = args.length > 2 ? Integer.parseInt(args[2]) : DEFAULT_CACHE_CAPACITY;

        List<Shard> shards = new ArrayList<>();
        for (int i = 0; i < shardCount; i++) {
            String shardName = "shard-" + i;
            JdbcUrlRepository primary = JdbcUrlRepository.sqlite(
                    DEFAULT_SHARD_DIR.resolve(shardName + "-primary.db"), shardName);
            JdbcUrlRepository replica = JdbcUrlRepository.sqlite(
                    DEFAULT_SHARD_DIR.resolve(shardName + "-replica-0.db"), shardName + "-replica-0");
            shards.add(new Shard(shardName, new ReplicatedShardRepository(primary, List.of(replica))));
        }

        ShardedUrlRepository shardedRepo = new ShardedUrlRepository(shards);
        CachingUrlRepository cachingRepo = new CachingUrlRepository(shardedRepo, cacheCapacity);

        BloomFilter bloomFilter = new BloomFilter(100_000, 0.01);
        SnowflakeIdGenerator idGenerator = new SnowflakeIdGenerator(1);
        UrlSecurityValidator securityValidator = new UrlSecurityValidator(true);
        AsyncClickAnalyticsProcessor analytics = new AsyncClickAnalyticsProcessor(cachingRepo::recordClickEvents);
        MetricsRegistry metrics = new MetricsRegistry();
        TokenBucketRateLimiter rateLimiter = new TokenBucketRateLimiter(120, 40.0, Clock.systemUTC());

        UrlShortenerService service = new UrlShortenerService(
                cachingRepo,
                Clock.systemUTC(),
                securityValidator,
                bloomFilter,
                idGenerator,
                analytics,
                metrics
        );

        UrlShortenerServer server = new UrlShortenerServer(
                port,
                service,
                cachingRepo,
                rateLimiter,
                metrics,
                bloomFilter,
                analytics
        );

        ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "expired-link-cleaner");
            t.setDaemon(true);
            return t;
        });
        cleaner.scheduleAtFixedRate(service::cleanupExpired, 60, 60, TimeUnit.SECONDS);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            cleaner.shutdownNow();
            server.stop();
            analytics.close();
            cachingRepo.close();
        }, "shutdown-hook"));

        server.start();
        System.out.printf(
                "URL Shortener running on http://localhost:%d (%d primary+replica SQLite shards in %s, LRU cache=%d)%n",
                server.getPort(), shardCount, DEFAULT_SHARD_DIR, cacheCapacity);
    }
}
