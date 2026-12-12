# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Stack

Zero-build static HTML/CSS/JS served directly by the Java 21 `UrlShortenerServer` at `GET /` (no Node/npm build step; backed by the existing `/api/v1/urls`, `/metrics`, and `/health` REST endpoints).

## Users

Software engineers demoing and testing their Java 21 URL shortener during development, portfolio walkthroughs, and system design interviews.

## Product Purpose

Provide a clean, fast browser workspace to shorten URLs, manage active links, and inspect live backend behavior (LRU cache, Bloom filter, consistent-hash SQLite shards, primary/replica health, and latency quantiles) without touching `curl`.

## Positioning

A zero-dependency Java 21 URL shortener console that pairs everyday link management with transparent, real-time visibility into its own caching, sharding, replication, and rate-limiting internals.

## Operating Context

Runs locally on `http://localhost:8080` via `make run` (JDK 21 + SQLite WAL shards). Used interactively in desktop and mobile browsers during local testing and live technical demos.

## Capabilities and Constraints

- Create shortened URLs with optional custom alias, TTL (seconds), and HTTP redirect type (`302` Temporary default vs `301` Permanent), surfacing `400` validation/SSRF errors and `409` duplicate-alias conflicts cleanly.
- View top-clicked / active links leaderboard, inspect per-link stats (`clicks`, `asyncClicks`, `redirectCode`, `expiresAt`), copy short URLs, test redirects, and delete links (`DELETE /api/v1/urls/{code}`).
- Live System Console displaying real-time data from `GET /metrics`: HTTP latency (`p50`/`p95`/`p99`), status counts, rate-limit & Bloom filter rejections, LRU cache capacity/size/hits/misses/hit-rate/evictions, Bloom filter bit size & estimated false-positive rate, async click analytics queue stats, per-shard row counts (`shard-0`..`shard-3`), and primary/replica health.
- Must remain 100% self-contained in Java + static web assets (`src/main/resources/web/` or served cleanly by `UrlShortenerServer`), with no external build tools or runtime CDNs required to function.

## Product Principles

- Keep core link creation and management immediately actionable without modal interruptions.
- Show real, live backend state from `/api/v1/urls` and `/metrics`—never mock or synthetic telemetry.
- Make every system-design internal (cache, Bloom filter, shards, replicas) scannable at a glance alongside link operations.
