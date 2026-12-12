package com.urlshortener.analytics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

public final class AsyncClickAnalyticsProcessor implements AutoCloseable {
    private static final int DEFAULT_QUEUE_CAPACITY = 10_000;
    private static final int DEFAULT_BATCH_SIZE = 100;

    private final BlockingQueue<ClickEvent> queue;
    private final Consumer<List<ClickEvent>> batchHandler;
    private final ConcurrentHashMap<String, AtomicLong> codeCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicLong> referrerCounts = new ConcurrentHashMap<>();
    private final LongAdder processed = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private volatile boolean closed;
    private final Thread worker;

    public AsyncClickAnalyticsProcessor() {
        this(DEFAULT_QUEUE_CAPACITY, null);
    }

    public AsyncClickAnalyticsProcessor(int queueCapacity) {
        this(queueCapacity, null);
    }

    public AsyncClickAnalyticsProcessor(Consumer<List<ClickEvent>> batchHandler) {
        this(DEFAULT_QUEUE_CAPACITY, batchHandler);
    }

    public AsyncClickAnalyticsProcessor(int queueCapacity, Consumer<List<ClickEvent>> batchHandler) {
        if (queueCapacity <= 0) {
            throw new IllegalArgumentException("queueCapacity must be positive");
        }
        this.queue = new LinkedBlockingQueue<>(queueCapacity);
        this.batchHandler = batchHandler;
        this.worker = new Thread(this::consume, "click-analytics-worker");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    public void publish(ClickEvent event) {
        Objects.requireNonNull(event, "event");
        if (closed || !queue.offer(event)) {
            dropped.increment();
        }
    }

    public long statsFor(String code) {
        Objects.requireNonNull(code, "code");
        AtomicLong count = codeCounts.get(code);
        return count == null ? 0L : count.get();
    }

    public long totalProcessed() {
        return processed.sum();
    }

    public long totalDropped() {
        return dropped.sum();
    }

    public List<String> topReferrers(int limit) {
        if (limit <= 0) {
            return Collections.emptyList();
        }

        List<Map.Entry<String, AtomicLong>> entries = new ArrayList<>(referrerCounts.entrySet());
        entries.sort(Comparator
                .comparingLong((Map.Entry<String, AtomicLong> entry) -> entry.getValue().get())
                .reversed()
                .thenComparing(Map.Entry::getKey));
        int size = Math.min(limit, entries.size());
        List<String> result = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            result.add(entries.get(i).getKey());
        }
        return Collections.unmodifiableList(result);
    }

    public void flushAndClose() {
        close();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        worker.interrupt();
        try {
            worker.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void consume() {
        List<ClickEvent> batch = new ArrayList<>(DEFAULT_BATCH_SIZE);
        while (!closed || !queue.isEmpty()) {
            ClickEvent event;
            try {
                event = queue.poll(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                if (!closed) {
                    continue;
                }
                continue;
            }

            if (event != null) {
                batch.add(event);
                while (batch.size() < DEFAULT_BATCH_SIZE) {
                    ClickEvent next = queue.poll();
                    if (next == null) {
                        break;
                    }
                    batch.add(next);
                }
                processBatch(batch);
                batch = new ArrayList<>(DEFAULT_BATCH_SIZE);
            }

            if (closed && queue.isEmpty()) {
                break;
            }
        }
    }

    private void processBatch(List<ClickEvent> batch) {
        if (batch.isEmpty()) {
            return;
        }
        for (ClickEvent event : batch) {
            codeCounts.computeIfAbsent(event.code(), ignored -> new AtomicLong()).incrementAndGet();
            if (event.referer() != null && !event.referer().isBlank()) {
                referrerCounts.computeIfAbsent(event.referer(), ignored -> new AtomicLong())
                        .incrementAndGet();
            }
            processed.increment();
        }
        if (batchHandler != null) {
            try {
                batchHandler.accept(Collections.unmodifiableList(new ArrayList<>(batch)));
            } catch (RuntimeException ignored) {
                // Analytics persistence failures must not stop click ingestion.
            }
        }
    }
}
