<img src="assets/icon.svg" width="64" height="64" alt="">

# Java URL Shortener (Production System Design Implementation)

A **Java 21** URL shortener built without Spring—combining JDK `HttpServer` + Virtual Threads, **Snowflake + Base62 IDs**, a **Bloom Filter**, a **Token Bucket Rate Limiter**, an $O(1)$ **LRU Cache**, **Consistent-Hash Database Sharding**, **Primary + Read-Replica Failover**, **SQLite (JDBC / WAL mode)** persistence, **Async Click Analytics**, **Prometheus/JSON Observability**, and a built-in **Virtual-Thread Load Tester**.

## Architecture

```text
Client Request
   │
   ▼
UrlShortenerServer (JDK HttpServer + Virtual Threads + TokenBucketRateLimiter + MetricsRegistry)
   │
   ▼
UrlShortenerService
   ├── UrlSecurityValidator   (scheme/length/blocklist/SSRF protection)
   ├── SnowflakeIdGenerator   (64-bit distributed IDs) + Base62 encoding + custom alias 409 check
   ├── BloomFilter            (fast negative-lookup rejection before cache/DB)
   └── AsyncClickAnalytics    (BlockingQueue producer-consumer click pipeline)
   │
   ▼
CachingUrlRepository (Bounded O(1) LRU Cache + ReentrantLock + Hit/Miss/Eviction Metrics)
   │
   ▼
ShardedUrlRepository (Consistent Hash Ring: FNV-1a + Murmur3 finalizer, 128 vnodes/shard)
   └── shard-0 .. shard-3 ──► ReplicatedShardRepository
                                 ├── Primary: SQLite WAL (writes + failover reads)
                                 └── Replica: SQLite WAL (round-robin reads + health tracking)
```

## Quickstart (Java 21+)

```bash
# Run all unit + integration + concurrency tests
make test

# Start server + web console on http://localhost:8080 (4 primary+replica SQLite shards in data/shards/)
make run

# Run built-in Virtual-Thread load test against a running server
make loadtest URL=http://localhost:8080/health N=500 C=25
```

## Web UI Console

Open `http://localhost:8080/` after running `make run` to access the zero-build **Routing Ledger & System Console** ([`index.html`](src/main/resources/web/index.html)), served directly by [`UrlShortenerServer.java`](src/main/java/com/urlshortener/http/UrlShortenerServer.java):
- Create short links with optional custom aliases, TTLs, and `302` / `301` redirect selection
- Filter, copy, inspect stats, test redirects, and delete active links
- Watch live SQLite shard distribution (`shard-0`..`shard-3`), replica health, LRU cache hit rate, Bloom filter state, HTTP `p50`/`p95`/`p99` latencies, and async analytics counts update automatically

Each link also has a dedicated stats page at `http://localhost:8080/{code}/stats` ([`stats.html`](src/main/resources/web/stats.html)) showing click totals, redirect type, creation/expiry times, and a copyable short URL. It includes a click-over-time chart with 24h/7d/30d/all ranges, top referrers, and a device (desktop/mobile/tablet/bot) breakdown. Open it from the **Stats** button in the ledger.

### Example Requests

```bash
# Create short URL (302 default, or permanent 301 + custom alias)
curl -s -X POST http://localhost:8080/api/v1/urls \
  -H "Content-Type: application/json" \
  -d '{"url":"https://openjdk.org/jeps/444","customCode":"jep444","ttlSeconds":3600,"permanent":true}'

# Follow redirect (301 or 302)
curl -i http://localhost:8080/jep444

# Link stats (DB clicks + async analytics clicks)
curl -s http://localhost:8080/api/v1/urls/jep444/stats

# Click analytics: hourly buckets + referrers + devices (range: 24h, 7d, 30d, all)
curl -s "http://localhost:8080/api/v1/urls/jep444/analytics?range=24h"

# Top clicked links
curl -s http://localhost:8080/api/v1/urls/top

# Delete link (204 No Content)
curl -i -X DELETE http://localhost:8080/api/v1/urls/jep444

# Live JSON & Prometheus observability metrics
curl -s http://localhost:8080/metrics
curl -s http://localhost:8080/metrics/prometheus
```

## System Design Checklist Coverage

- [x] **Capacity estimation (RPS, storage, traffic):** [docs/SYSTEM_DESIGN.md](docs/SYSTEM_DESIGN.md)
- [x] **REST API design:** [`UrlShortenerServer.java`](src/main/java/com/urlshortener/http/UrlShortenerServer.java) (`/api/v1/urls`, `DELETE`, `stats`, `analytics`, `top`, `metrics`, `health`)
- [x] **HTTP redirects (301 vs 302):** [`ShortUrl.java`](src/main/java/com/urlshortener/model/ShortUrl.java), [`UrlShortenerServer.java`](src/main/java/com/urlshortener/http/UrlShortenerServer.java)
- [x] **Base62 encoding:** [`Base62.java`](src/main/java/com/urlshortener/util/Base62.java)
- [x] **Unique & Distributed ID generation:** [`SnowflakeIdGenerator.java`](src/main/java/com/urlshortener/id/SnowflakeIdGenerator.java)
- [x] **Hashing & collision handling:** [`ConsistentHashRouter.java`](src/main/java/com/urlshortener/store/ConsistentHashRouter.java), [`DuplicateAliasException.java`](src/main/java/com/urlshortener/exception/DuplicateAliasException.java)
- [x] **SQL vs NoSQL & Database schema & indexing:** [`JdbcUrlRepository.java`](src/main/java/com/urlshortener/store/JdbcUrlRepository.java), [docs/SYSTEM_DESIGN.md](docs/SYSTEM_DESIGN.md)
- [x] **Database replication, sharding, HA & failover:** [`ShardedUrlRepository.java`](src/main/java/com/urlshortener/store/ShardedUrlRepository.java), [`ReplicatedShardRepository.java`](src/main/java/com/urlshortener/store/ReplicatedShardRepository.java)
- [x] **Caching strategies, invalidation & eviction:** [`LruCache.java`](src/main/java/com/urlshortener/cache/LruCache.java), [`CachingUrlRepository.java`](src/main/java/com/urlshortener/store/CachingUrlRepository.java)
- [x] **Bloom filters:** [`BloomFilter.java`](src/main/java/com/urlshortener/filter/BloomFilter.java)
- [x] **Load balancing, Horizontal vs vertical scaling & CAP theorem:** [`ReplicatedShardRepository.java`](src/main/java/com/urlshortener/store/ReplicatedShardRepository.java), [docs/SYSTEM_DESIGN.md](docs/SYSTEM_DESIGN.md)
- [x] **Async click processing & analytics:** batched events persisted to SQLite `click_events`, aggregated into hourly/daily time series with referrer and device breakdowns — [`AsyncClickAnalyticsProcessor.java`](src/main/java/com/urlshortener/analytics/AsyncClickAnalyticsProcessor.java), [`ClickEvent.java`](src/main/java/com/urlshortener/analytics/ClickEvent.java), [`ClickAnalytics.java`](src/main/java/com/urlshortener/analytics/ClickAnalytics.java)
- [x] **Rate limiting:** [`TokenBucketRateLimiter.java`](src/main/java/com/urlshortener/ratelimit/TokenBucketRateLimiter.java)
- [x] **URL expiration & deletion:** [`UrlShortenerService.java`](src/main/java/com/urlshortener/service/UrlShortenerService.java)
- [x] **Security & malicious URL detection:** [`UrlSecurityValidator.java`](src/main/java/com/urlshortener/security/UrlSecurityValidator.java)
- [x] **Monitoring & observability:** [`MetricsRegistry.java`](src/main/java/com/urlshortener/observability/MetricsRegistry.java) (`/metrics`, `/metrics/prometheus`)
- [x] **Load testing:** [`LoadTester.java`](src/main/java/com/urlshortener/loadtest/LoadTester.java) (`make loadtest`)
