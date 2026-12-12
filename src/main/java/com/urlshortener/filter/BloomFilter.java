package com.urlshortener.filter;

import java.util.BitSet;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public final class BloomFilter {
    private static final long FNV_OFFSET = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;

    private final BitSet bits;
    private final int bitCount;
    private final int hashCount;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private long itemCount;

    public BloomFilter(int expectedInsertions, double falsePositiveProbability) {
        if (expectedInsertions <= 0) {
            throw new IllegalArgumentException("expectedInsertions must be positive");
        }
        if (falsePositiveProbability <= 0.0 || falsePositiveProbability >= 1.0
                || Double.isNaN(falsePositiveProbability)) {
            throw new IllegalArgumentException("falsePositiveProbability must be between 0 and 1");
        }

        double ln2 = Math.log(2.0);
        long computedBitCount = (long) Math.ceil(
                -(expectedInsertions * Math.log(falsePositiveProbability)) / (ln2 * ln2));
        if (computedBitCount > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Bloom filter size exceeds Integer.MAX_VALUE");
        }
        this.bitCount = Math.max(1, (int) computedBitCount);
        this.hashCount = Math.max(1, (int) Math.round((bitCount / (double) expectedInsertions) * ln2));
        this.bits = new BitSet(bitCount);
    }

    public void add(String item) {
        Objects.requireNonNull(item, "item");
        lock.writeLock().lock();
        try {
            for (int i = 0; i < hashCount; i++) {
                bits.set(indexFor(item, i));
            }
            itemCount++;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean mightContain(String item) {
        Objects.requireNonNull(item, "item");
        lock.readLock().lock();
        try {
            for (int i = 0; i < hashCount; i++) {
                if (!bits.get(indexFor(item, i))) {
                    return false;
                }
            }
            return true;
        } finally {
            lock.readLock().unlock();
        }
    }

    public double estimatedFalsePositiveRate() {
        lock.readLock().lock();
        try {
            double exponent = -(hashCount * (double) itemCount) / bitCount;
            return Math.pow(1.0 - Math.exp(exponent), hashCount);
        } finally {
            lock.readLock().unlock();
        }
    }

    public int bitSize() {
        return bitCount;
    }

    public int hashCount() {
        return hashCount;
    }

    public long itemCount() {
        lock.readLock().lock();
        try {
            return itemCount;
        } finally {
            lock.readLock().unlock();
        }
    }

    private int indexFor(String item, int i) {
        long h1 = fnv1a(item);
        long h2 = murmurFinalizer(h1 ^ 0x9e3779b97f4a7c15L);
        h2 |= 1L;
        long combined = h1 + (i * h2);
        combined = murmurFinalizer(combined);
        return (int) ((combined & Long.MAX_VALUE) % bitCount);
    }

    private static long fnv1a(String value) {
        long hash = FNV_OFFSET;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            hash ^= c & 0xff;
            hash *= FNV_PRIME;
            hash ^= (c >>> 8) & 0xff;
            hash *= FNV_PRIME;
        }
        return hash;
    }

    private static long murmurFinalizer(long value) {
        value ^= value >>> 33;
        value *= 0xff51afd7ed558ccdL;
        value ^= value >>> 33;
        value *= 0xc4ceb9fe1a85ec53L;
        value ^= value >>> 33;
        return value;
    }
}
