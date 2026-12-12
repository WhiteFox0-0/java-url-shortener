package com.urlshortener.id;

import java.time.Instant;

public final class SnowflakeIdGenerator {

    public static final long EPOCH_MILLIS = Instant.parse("2025-01-01T00:00:00Z").toEpochMilli();

    private static final int NODE_ID_BITS = 10;
    private static final int SEQUENCE_BITS = 12;
    private static final int SEQUENCE_SHIFT = 0;
    private static final int NODE_ID_SHIFT = SEQUENCE_BITS;
    private static final int TIMESTAMP_SHIFT = SEQUENCE_BITS + NODE_ID_BITS;

    public static final int MAX_NODE_ID = (1 << NODE_ID_BITS) - 1;
    public static final int MAX_SEQUENCE = (1 << SEQUENCE_BITS) - 1;
    private static final long SEQUENCE_MASK = MAX_SEQUENCE;

    private static final long MAX_CLOCK_BACKWARD_MS = 5_000L;

    private final int nodeId;
    private long lastTimestamp = -1L;
    private long sequence = 0L;

    public SnowflakeIdGenerator(int nodeId) {
        if (nodeId < 0 || nodeId > MAX_NODE_ID) {
            throw new IllegalArgumentException("nodeId must be between 0 and " + MAX_NODE_ID);
        }
        this.nodeId = nodeId;
    }

    public synchronized long nextId() {
        long timestamp = currentTimeMillis();
        if (timestamp < lastTimestamp) {
            long drift = lastTimestamp - timestamp;
            if (drift > MAX_CLOCK_BACKWARD_MS) {
                throw new IllegalStateException(
                        "Clock moved backwards by " + drift + "ms; refusing to generate IDs");
            }
            timestamp = waitUntil(lastTimestamp);
        }

        if (timestamp == lastTimestamp) {
            sequence = (sequence + 1) & SEQUENCE_MASK;
            if (sequence == 0L) {
                timestamp = waitUntil(lastTimestamp + 1L);
            }
        } else {
            sequence = 0L;
        }

        lastTimestamp = timestamp;
        return ((timestamp - EPOCH_MILLIS) << TIMESTAMP_SHIFT)
                | ((long) nodeId << NODE_ID_SHIFT)
                | (sequence << SEQUENCE_SHIFT);
    }

    public int getNodeId() {
        return nodeId;
    }

    public static long extractTimestamp(long id) {
        return (id >>> TIMESTAMP_SHIFT) + EPOCH_MILLIS;
    }

    private static long waitUntil(long targetMillis) {
        long now = currentTimeMillis();
        while (now < targetMillis) {
            Thread.onSpinWait();
            now = currentTimeMillis();
        }
        return now;
    }

    private static long currentTimeMillis() {
        return System.currentTimeMillis();
    }
}
