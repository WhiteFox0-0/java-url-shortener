package com.urlshortener.loadtest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

public final class LoadTester {

    private LoadTester() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("Usage: LoadTester <targetUrl> [totalRequests=200] [concurrency=20]");
            return;
        }
        String targetUrl = args[0];
        int totalRequests = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        int concurrency = args.length > 2 ? Integer.parseInt(args[2]) : 20;
        if (totalRequests < 1 || concurrency < 1) {
            System.out.println("totalRequests and concurrency must be positive");
            return;
        }

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        HttpRequest request = HttpRequest.newBuilder(URI.create(targetUrl))
                .GET()
                .timeout(Duration.ofSeconds(30))
                .build();

        Semaphore permits = new Semaphore(concurrency);
        ConcurrentHashMap<Integer, AtomicLong> statuses = new ConcurrentHashMap<>();
        List<Long> latenciesNanos = Collections.synchronizedList(new ArrayList<>(totalRequests));

        long startNanos = System.nanoTime();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(totalRequests);
            for (int i = 0; i < totalRequests; i++) {
                futures.add(executor.submit(() -> {
                    boolean acquired = false;
                    try {
                        permits.acquire();
                        acquired = true;
                        long requestStart = System.nanoTime();
                        int status;
                        try {
                            HttpResponse<Void> response =
                                    client.send(request, HttpResponse.BodyHandlers.discarding());
                            status = response.statusCode();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            status = -1;
                        } catch (Exception failure) {
                            status = -1;
                        }
                        long elapsed = System.nanoTime() - requestStart;
                        latenciesNanos.add(elapsed);
                        statuses.computeIfAbsent(status, key -> new AtomicLong()).incrementAndGet();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (acquired) {
                            permits.release();
                        }
                    }
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (Exception ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        double elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;

        List<Double> latenciesMs = new ArrayList<>(latenciesNanos.size());
        for (long nanos : latenciesNanos) {
            latenciesMs.add(nanos / 1_000_000.0);
        }
        Collections.sort(latenciesMs);

        System.out.printf(Locale.ROOT, "Target:        %s%n", targetUrl);
        System.out.printf(Locale.ROOT, "Requests:      %d (concurrency %d)%n", totalRequests, concurrency);
        System.out.printf(Locale.ROOT, "Elapsed:       %.3fs%n", elapsedSeconds);
        System.out.printf(Locale.ROOT, "Throughput:    %.2f req/s%n",
                elapsedSeconds > 0 ? totalRequests / elapsedSeconds : 0.0);
        System.out.println("Status codes:");
        Map<Integer, Long> sortedStatuses = new TreeMap<>();
        statuses.forEach((status, count) -> sortedStatuses.put(status, count.get()));
        sortedStatuses.forEach((status, count) -> {
            String label = status == -1 ? "ERROR" : Integer.toString(status);
            System.out.printf(Locale.ROOT, "  %-6s %d%n", label, count);
        });
        System.out.printf(Locale.ROOT,
                "Latency (ms):  p50=%.2f p95=%.2f p99=%.2f max=%.2f%n",
                percentile(latenciesMs, 50.0),
                percentile(latenciesMs, 95.0),
                percentile(latenciesMs, 99.0),
                latenciesMs.isEmpty() ? 0.0 : latenciesMs.get(latenciesMs.size() - 1));
    }

    static double percentile(List<Double> sortedValues, double percentile) {
        if (sortedValues.isEmpty()) {
            return 0.0;
        }
        int rank = (int) Math.ceil(percentile / 100.0 * sortedValues.size());
        if (rank < 1) {
            rank = 1;
        }
        if (rank > sortedValues.size()) {
            rank = sortedValues.size();
        }
        return sortedValues.get(rank - 1);
    }
}
