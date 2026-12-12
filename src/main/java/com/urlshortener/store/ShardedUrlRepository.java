package com.urlshortener.store;

import com.urlshortener.analytics.ClickAnalytics;
import com.urlshortener.analytics.ClickEvent;
import com.urlshortener.model.ShortUrl;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Horizontal sharding router that distributes keys across N physical UrlRepository shards.
 */
public class ShardedUrlRepository implements UrlRepository {

    public record Shard(String name, UrlRepository repository) {
    }

    private static final long INITIAL_SEQUENCE = 1000L;
    private static final int DEFAULT_VIRTUAL_NODES = 128;

    private final List<Shard> shards;
    private final ConsistentHashRouter<Shard> router;
    private final AtomicLong idSequence;

    public ShardedUrlRepository(List<Shard> shards) {
        this(shards, DEFAULT_VIRTUAL_NODES);
    }

    public ShardedUrlRepository(List<Shard> shards, int virtualNodesPerShard) {
        Objects.requireNonNull(shards, "shards must not be null");
        if (shards.isEmpty()) {
            throw new IllegalArgumentException("At least one shard is required");
        }
        this.shards = List.copyOf(shards);
        this.router = new ConsistentHashRouter<>(this.shards, virtualNodesPerShard);

        long globalMaxId = INITIAL_SEQUENCE - 1;
        for (Shard shard : this.shards) {
            globalMaxId = Math.max(globalMaxId, shard.repository().maxNumericId());
        }
        this.idSequence = new AtomicLong(globalMaxId + 1);
    }

    @Override
    public long nextId() {
        return idSequence.getAndIncrement();
    }

    @Override
    public void save(ShortUrl shortUrl) {
        shardFor(shortUrl.code()).repository().save(shortUrl);
    }

    @Override
    public Optional<ShortUrl> findByCode(String code) {
        return shardFor(code).repository().findByCode(code);
    }

    @Override
    public void incrementClicks(String code) {
        shardFor(code).repository().incrementClicks(code);
    }

    @Override
    public void recordClickEvents(List<ClickEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        Map<Shard, List<ClickEvent>> byShard = new LinkedHashMap<>();
        for (ClickEvent event : events) {
            byShard.computeIfAbsent(shardFor(event.code()), ignored -> new ArrayList<>()).add(event);
        }
        for (Map.Entry<Shard, List<ClickEvent>> entry : byShard.entrySet()) {
            entry.getKey().repository().recordClickEvents(entry.getValue());
        }
    }

    @Override
    public ClickAnalytics clickAnalytics(String code, String range,
                                         long sinceMillis, long untilMillis, long bucketMillis) {
        return shardFor(code).repository().clickAnalytics(code, range, sinceMillis, untilMillis, bucketMillis);
    }

    @Override
    public Collection<ShortUrl> findAll() {
        List<ShortUrl> all = new ArrayList<>();
        for (Shard shard : shards) {
            all.addAll(shard.repository().findAll());
        }
        return all;
    }

    @Override
    public boolean deleteByCode(String code) {
        return shardFor(code).repository().deleteByCode(code);
    }

    @Override
    public int deleteExpired(Instant now) {
        int removed = 0;
        for (Shard shard : shards) {
            removed += shard.repository().deleteExpired(now);
        }
        return removed;
    }

    @Override
    public long maxNumericId() {
        long max = 0L;
        for (Shard shard : shards) {
            max = Math.max(max, shard.repository().maxNumericId());
        }
        return max;
    }

    @Override
    public Map<String, Long> shardCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Shard shard : shards) {
            long count = shard.repository().shardCounts().values().stream()
                    .mapToLong(Long::longValue)
                    .sum();
            counts.put(shard.name(), count);
        }
        return counts;
    }

    public String shardNameFor(String code) {
        return shardFor(code).name();
    }

    public List<Shard> shards() {
        return shards;
    }

    private Shard shardFor(String code) {
        return router.route(code);
    }

    @Override
    public void close() {
        for (Shard shard : shards) {
            shard.repository().close();
        }
    }
}
