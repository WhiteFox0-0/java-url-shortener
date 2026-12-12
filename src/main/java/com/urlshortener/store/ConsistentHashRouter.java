package com.urlshortener.store;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Consistent hash ring (FNV-1a 64-bit + virtual nodes) for partitioning keys evenly across shards.
 */
public class ConsistentHashRouter<T> {

    private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private final NavigableMap<Long, T> ring = new TreeMap<>();

    public ConsistentHashRouter(List<T> shards, int virtualNodesPerShard) {
        Objects.requireNonNull(shards, "shards must not be null");
        if (shards.isEmpty()) {
            throw new IllegalArgumentException("At least one shard is required");
        }
        if (virtualNodesPerShard <= 0) {
            throw new IllegalArgumentException("virtualNodesPerShard must be positive");
        }
        for (int shardIndex = 0; shardIndex < shards.size(); shardIndex++) {
            T shard = shards.get(shardIndex);
            for (int v = 0; v < virtualNodesPerShard; v++) {
                long hash = fnv1a64("shard-" + shardIndex + "#vn-" + v);
                ring.put(hash, shard);
            }
        }
    }

    public T route(String key) {
        Objects.requireNonNull(key, "key must not be null");
        long hash = fnv1a64(key);
        var entry = ring.ceilingEntry(hash);
        return (entry != null ? entry : ring.firstEntry()).getValue();
    }

    static long fnv1a64(String input) {
        long hash = FNV_OFFSET_BASIS;
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        for (byte b : bytes) {
            hash ^= (b & 0xffL);
            hash *= FNV_PRIME;
        }
        // MurmurHash3 64-bit finalizer for strong avalanche on short sequential keys (e.g. "g8", "g9").
        hash ^= (hash >>> 33);
        hash *= 0xff51afd7ed558ccdL;
        hash ^= (hash >>> 33);
        hash *= 0xc4ceb9fe1a85ec53L;
        hash ^= (hash >>> 33);
        return hash;
    }
}
