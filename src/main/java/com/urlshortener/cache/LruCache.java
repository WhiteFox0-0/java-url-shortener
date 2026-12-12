package com.urlshortener.cache;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;

/**
 * Thread-safe O(1) bounded LRU cache built with a HashMap and doubly-linked list.
 */
public class LruCache<K, V> {

    private static final class Node<K, V> {
        final K key;
        V value;
        Node<K, V> prev;
        Node<K, V> next;

        Node(K key, V value) {
            this.key = key;
            this.value = value;
        }
    }

    private final int capacity;
    private final Map<K, Node<K, V>> index = new HashMap<>();
    private final Node<K, V> head = new Node<>(null, null); // Sentinel MRU
    private final Node<K, V> tail = new Node<>(null, null); // Sentinel LRU
    private final ReentrantLock lock = new ReentrantLock();

    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong evictions = new AtomicLong();

    public LruCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
        this.head.next = this.tail;
        this.tail.prev = this.head;
    }

    public Optional<V> get(K key) {
        lock.lock();
        try {
            Node<K, V> node = index.get(key);
            if (node == null) {
                misses.incrementAndGet();
                return Optional.empty();
            }
            moveToFront(node);
            hits.incrementAndGet();
            return Optional.of(node.value);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Looks up a cached value without mutating LRU order or hit/miss metrics.
     */
    public Optional<V> peek(K key) {
        lock.lock();
        try {
            Node<K, V> node = index.get(key);
            return node == null ? Optional.empty() : Optional.of(node.value);
        } finally {
            lock.unlock();
        }
    }

    public void put(K key, V value) {
        lock.lock();
        try {
            Node<K, V> existing = index.get(key);
            if (existing != null) {
                existing.value = value;
                moveToFront(existing);
                return;
            }
            if (index.size() >= capacity) {
                evictLeastRecentlyUsed();
            }
            Node<K, V> node = new Node<>(key, value);
            index.put(key, node);
            insertAfterHead(node);
        } finally {
            lock.unlock();
        }
    }

    public boolean remove(K key) {
        lock.lock();
        try {
            Node<K, V> removed = index.remove(key);
            if (removed == null) {
                return false;
            }
            unlink(removed);
            return true;
        } finally {
            lock.unlock();
        }
    }

    public int removeIf(BiPredicate<K, V> predicate) {
        lock.lock();
        try {
            int removed = 0;
            Node<K, V> current = head.next;
            while (current != tail) {
                Node<K, V> next = current.next;
                if (predicate.test(current.key, current.value)) {
                    index.remove(current.key);
                    unlink(current);
                    removed++;
                }
                current = next;
            }
            return removed;
        } finally {
            lock.unlock();
        }
    }

    public CacheStats stats() {
        lock.lock();
        try {
            long h = hits.get();
            long m = misses.get();
            long total = h + m;
            double rate = total == 0 ? 0.0 : (double) h / total;
            return new CacheStats(capacity, index.size(), h, m, evictions.get(), rate);
        } finally {
            lock.unlock();
        }
    }

    private void evictLeastRecentlyUsed() {
        Node<K, V> lru = tail.prev;
        if (lru != head) {
            index.remove(lru.key);
            unlink(lru);
            evictions.incrementAndGet();
        }
    }

    private void moveToFront(Node<K, V> node) {
        unlink(node);
        insertAfterHead(node);
    }

    private void insertAfterHead(Node<K, V> node) {
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private void unlink(Node<K, V> node) {
        node.prev.next = node.next;
        node.next.prev = node.prev;
    }
}
