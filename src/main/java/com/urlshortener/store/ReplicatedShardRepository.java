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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class ReplicatedShardRepository implements UrlRepository {

    private final UrlRepository primary;
    private final List<UrlRepository> replicas;
    private final List<String> replicaNames;
    private final ConcurrentHashMap<String, Boolean> health = new ConcurrentHashMap<>();
    private final List<AtomicLong> replicaReadCounters = new ArrayList<>();
    private final AtomicInteger roundRobin = new AtomicInteger();
    private final AtomicLong primaryReads = new AtomicLong();
    private final AtomicLong replicaReads = new AtomicLong();

    public ReplicatedShardRepository(UrlRepository primary, List<UrlRepository> readReplicas) {
        this.primary = Objects.requireNonNull(primary, "primary must not be null");
        Objects.requireNonNull(readReplicas, "readReplicas must not be null");
        this.replicas = List.copyOf(readReplicas);
        List<String> names = new ArrayList<>(this.replicas.size());
        for (int i = 0; i < this.replicas.size(); i++) {
            String name = "replica-" + i;
            names.add(name);
            health.put(name, Boolean.TRUE);
            replicaReadCounters.add(new AtomicLong());
        }
        this.replicaNames = List.copyOf(names);
    }

    @Override
    public long nextId() {
        return primary.nextId();
    }

    @Override
    public void save(ShortUrl shortUrl) {
        primary.save(shortUrl);
        replicate(replica -> replica.save(shortUrl));
    }

    @Override
    public Optional<ShortUrl> findByCode(String code) {
        Optional<ShortUrl> result = read(replica -> replica.findByCode(code));
        if (result != null) {
            return result;
        }
        primaryReads.incrementAndGet();
        return primary.findByCode(code);
    }

    @Override
    public void incrementClicks(String code) {
        primary.incrementClicks(code);
        replicate(replica -> replica.incrementClicks(code));
    }

    @Override
    public void recordClickEvents(List<ClickEvent> events) {
        primary.recordClickEvents(events);
    }

    @Override
    public ClickAnalytics clickAnalytics(String code, String range,
                                         long sinceMillis, long untilMillis, long bucketMillis) {
        return primary.clickAnalytics(code, range, sinceMillis, untilMillis, bucketMillis);
    }

    @Override
    public Collection<ShortUrl> findAll() {
        Collection<ShortUrl> result = read(replica -> replica.findAll());
        if (result != null) {
            return result;
        }
        primaryReads.incrementAndGet();
        return primary.findAll();
    }

    @Override
    public boolean deleteByCode(String code) {
        boolean removed = primary.deleteByCode(code);
        replicate(replica -> replica.deleteByCode(code));
        return removed;
    }

    @Override
    public int deleteExpired(Instant now) {
        int removed = primary.deleteExpired(now);
        replicate(replica -> replica.deleteExpired(now));
        return removed;
    }

    @Override
    public long maxNumericId() {
        return primary.maxNumericId();
    }

    @Override
    public Map<String, Long> shardCounts() {
        return primary.shardCounts();
    }

    public Map<String, Boolean> replicaHealth() {
        return Map.copyOf(health);
    }

    public long primaryReadCount() {
        return primaryReads.get();
    }

    public long replicaReadCount() {
        return replicaReads.get();
    }

    public Map<String, Long> replicaReadCounts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (int i = 0; i < replicaNames.size(); i++) {
            counts.put(replicaNames.get(i), replicaReadCounters.get(i).get());
        }
        return counts;
    }

    private <T> T read(java.util.function.Function<UrlRepository, T> operation) {
        int size = replicas.size();
        if (size == 0) {
            return null;
        }
        int start = Math.floorMod(roundRobin.getAndIncrement(), size);
        for (int offset = 0; offset < size; offset++) {
            int index = (start + offset) % size;
            String name = replicaNames.get(index);
            if (!health.getOrDefault(name, Boolean.TRUE)) {
                continue;
            }
            try {
                T result = operation.apply(replicas.get(index));
                replicaReads.incrementAndGet();
                replicaReadCounters.get(index).incrementAndGet();
                health.put(name, Boolean.TRUE);
                return result;
            } catch (RuntimeException ex) {
                health.put(name, Boolean.FALSE);
            }
        }
        return null;
    }

    private void replicate(Consumer<UrlRepository> operation) {
        for (int i = 0; i < replicas.size(); i++) {
            String name = replicaNames.get(i);
            try {
                operation.accept(replicas.get(i));
                health.put(name, Boolean.TRUE);
            } catch (RuntimeException ex) {
                health.put(name, Boolean.FALSE);
            }
        }
    }

    @Override
    public void close() {
        primary.close();
        for (UrlRepository replica : replicas) {
            try {
                replica.close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
