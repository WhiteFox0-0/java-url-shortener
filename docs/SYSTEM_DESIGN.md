# System Design — URL Shortener

Practical design reference for this codebase. Numbers assume a read-heavy product
(100:1 read:write) and a single-region deployment that can grow horizontally.

## 1. Capacity Estimation

Assumptions:

- 100M new links per month (≈ 38.6 writes/s → round to **40 write RPS**).
- Read:write ratio 100:1 → **~4,000 read RPS**.
- Average stored record ≈ 500 B (7-char code, ~100 B URL, timestamps, click counters, overhead).
- Retention 5 years.

| Metric | Calculation | Estimate |
| --- | --- | --- |
| Write throughput | 100M / 2.6M s | ~40 RPS |
| Read throughput | 40 RPS × 100 | ~4,000 RPS |
| Links stored (5y) | 100M × 12 × 5 | ~6 billion |
| Raw storage | 6B × 500 B | ~3 TB |
| Storage with indexes + 2 replicas | 3 TB × ~3 | ~9–10 TB |
| Bandwidth (reads) | 4,000 × ~1 KB | ~4 MB/s |
| Cache for hot set | top 10M links × ~200 B | ~2 GB (provision 8–16 GB) |

Provision Redis at 8–16 GB for the hot set plus connection/allocator overhead,
and plan database capacity for the 3–4× index/backup multiplier.

## 2. REST API and 301 vs 302

```
POST   /api/v1/urls              { "url": "...", "expiresAt": "..."? }  -> 201 { code, shortUrl }
GET    /{code}                                                         -> 301/302 Location
GET    /api/v1/urls/{code}/stats                                       -> 200 { clicks, createdAt, ... }
GET    /api/v1/urls/{code}/analytics?range=24h|7d|30d|all              -> 200 { buckets[], referrers[], devices[] }
DELETE /api/v1/urls/{code}                                             -> 204
```

**301 Moved Permanently**

- Browsers and intermediaries cache it; subsequent visits skip the service.
- Lowest latency and load, but click analytics are lost (cache hit never reaches us).
- Best for permanent links where analytics do not matter.

**302 Found (default here)**

- Not cached by default, so every click hits the service and is counted.
- Enables expiry, revocation, rate limiting, and click analytics.
- Slightly more traffic; mitigate with short `Cache-Control` on the redirect response.

Use 301 only when the destination never changes and analytics are unimportant.
`307`/`308` preserve the HTTP method; not needed for GET redirects.

## 3. Base62 + Snowflake IDs

- **Snowflake layout (64 bits):** 41-bit timestamp (ms since 2025-01-01), 10-bit
  node ID (0–1023), 12-bit sequence (0–4095 per ms per node).
- Capacity: 4,096 IDs/ms/node ≈ 4M IDs/s per node; 1,024 nodes.
- Encode the numeric ID in Base62: `0-9A-Za-z`. `62^7 ≈ 3.5 trillion` codes,
  so 7 characters is enough for decades at this volume.
- IDs are unique per node without coordination; no central sequence needed.

**Collision handling.** With correctly assigned node IDs collisions do not occur.
Defense in depth:

1. Unique constraint on `code` (and on the numeric ID).
2. On a duplicate-key error, generate the next ID and retry (bounded retries).
3. Never reuse IDs; never recycle codes after deletion during the retention window.

## 4. SQL vs NoSQL, Sharding, Primary/Replica

**SQL (PostgreSQL/MySQL)** suits this workload: small rows, point lookups by
primary key, strong uniqueness constraints, easy expiry cleanup. Choose NoSQL
(Cassandra/DynamoDB) only at multi-region/very-high-write scale, accepting
eventual consistency.

**Sharding.** Shard by `hash(code)` with consistent hashing, or range-shard by
the numeric Snowflake ID for locality. `ShardedUrlRepository` and
`ConsistentHashRouter` in this repo implement the consistent-hash approach.
Aim for shards small enough to fail over quickly (hundreds of GB, not tens of TB).

**Primary/replica failover** (`ReplicatedShardRepository`):

- Writes go to the primary, then replicate to all replicas.
- Reads load-balance round-robin across healthy replicas; fall back to primary on
  replica error or when every replica is unhealthy.
- Health is tracked per replica; a failed write/read marks it unhealthy, and a
  later successful operation recovers it.
- Production failover: health-check the primary, promote a caught-up replica,
  re-point writers, keep writes idempotent so retries are safe. Monitor
  replication lag and alert before reads go stale.

## 5. Caching and Bloom Filters

**Cache-aside (default).** On read: check cache → on miss load from DB → populate
cache. On write: update DB, then invalidate the key. Simple and robust.

**Write-through.** Write DB and cache together; lower read miss rate but higher
write latency and risk of caching values that are never read.

**Eviction.** LRU (see `LruCache`) sized to the hot set. TTL = min(link expiry,
fixed max, e.g. 24 h) to bound staleness. Negative-cache misses briefly to blunt
scans for nonexistent codes.

**Bloom filter.** Before cache/DB, test whether a code can exist. False positives
are fine (fall through to DB); false negatives are impossible. At 1% false
positive rate the filter needs ≈ `-n·ln(p)/(ln2)^2` bits: ~7 GB for 6B keys, so
shard or rotate it by period rather than holding one monolithic filter. Count
rejections in `MetricsRegistry.recordBloomRejection()`.

Never trust a Bloom-positive as existence; always confirm before redirecting.

## 6. Scaling, CAP, Analytics, Rate Limiting, Security, Observability

**Load balancing.** L7 load balancer in front of stateless app nodes using
least-connections or round-robin with health checks. No sticky sessions; all
state lives in DB/cache.

**Horizontal vs vertical.** Scale reads horizontally by adding app nodes and
replicas; scale writes by sharding. Vertical scaling is a short-term lever only.

**CAP theorem.** Partition tolerance is mandatory. Prefer **AP** on the read
path (serve slightly stale replicas) and **CP** on the write path (unique codes,
single primary per shard). Be explicit about the read-after-write window.

**Click event store.** Every redirect also writes a row to a per-shard
`click_events(code, ts, referrer, device)` table via the async batch processor.
The per-link stats page reads pre-aggregated hourly/daily buckets (SQL
`GROUP BY`), top referrers, and device counts from that table, so charts never
scan the full event log on each request.

**Kafka / async click analytics.** Keep the redirect path fast: publish a click
event (`code`, timestamp, IP hash, user agent, referer) to Kafka, and let stream
processors (Kafka Streams/Flink) or batch jobs update counters and the warehouse.
The redirect never waits on analytics writes.

**Rate limiting.** Token bucket per IP/API key at the gateway or in Redis;
return `429 Too Many Requests` with `Retry-After`. Record
`MetricsRegistry.recordRateLimitRejection()`. Separate limits for create vs
redirect, and tighter limits for unauthenticated traffic.

**Security.**

- HTTPS everywhere; HSTS.
- Validate URLs: allow only `http`/`https`, reject private/loopback/link-local
  addresses to prevent SSRF, cap length.
- Prevent open-redirect abuse: treat short links as untrusted outbound.
- Authenticate management APIs; scope keys; rotate secrets.
- Hash or truncate IP/user-agent data in analytics (privacy).
- Abuse detection (phishing/malware blocklists) before redirect.

**Observability.**

- Metrics: request rate, status counts, p50/p95/p99 latency, cache hit ratio,
  Bloom rejections, rate-limit rejections, 301/302 split, replication lag, Kafka
  consumer lag.
- `MetricsRegistry` exposes `toPrometheusText(extraMetrics)` for scraping and
  `toJsonSummary()` for dashboards/health endpoints.
- `LoadTester` provides virtual-thread throughput and latency percentiles for
  capacity checks (redirects are not followed, so 301/302 are measured directly).
- Distributed tracing on create/redirect paths; structured logs with request ID.
- Alerts: p99 latency SLO, error-rate burn, replication lag, consumer lag, cache
  eviction spike.
