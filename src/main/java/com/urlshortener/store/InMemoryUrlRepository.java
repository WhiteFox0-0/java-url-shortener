package com.urlshortener.store;

import com.urlshortener.model.ShortUrl;
import com.urlshortener.util.Base62;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe in-memory repository backed by ConcurrentHashMap with optional NIO file persistence.
 */
public class InMemoryUrlRepository implements UrlRepository {

    private static final long INITIAL_SEQUENCE = 1000L;

    private final ConcurrentHashMap<String, ShortUrl> byCode = new ConcurrentHashMap<>();
    private final AtomicLong idSequence = new AtomicLong(INITIAL_SEQUENCE);

    @Override
    public long nextId() {
        return idSequence.getAndIncrement();
    }

    @Override
    public void save(ShortUrl shortUrl) {
        byCode.put(shortUrl.code(), shortUrl);
    }

    @Override
    public Optional<ShortUrl> findByCode(String code) {
        return Optional.ofNullable(byCode.get(code));
    }

    @Override
    public void incrementClicks(String code) {
        ShortUrl entry = byCode.get(code);
        if (entry != null) {
            entry.incrementClicks();
        }
    }

    @Override
    public Collection<ShortUrl> findAll() {
        return Collections.unmodifiableCollection(byCode.values());
    }

    @Override
    public boolean deleteByCode(String code) {
        return byCode.remove(code) != null;
    }

    @Override
    public int deleteExpired(Instant now) {
        int removed = 0;
        for (var entry : byCode.entrySet()) {
            if (entry.getValue().isExpired(now) && byCode.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
        return removed;
    }

    @Override
    public long maxNumericId() {
        long maxId = 0L;
        for (String code : byCode.keySet()) {
            try {
                maxId = Math.max(maxId, Base62.decode(code));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return maxId;
    }

    /**
     * Atomically writes all stored links to disk using UTF-8 TSV with Base64-encoded URLs.
     */
    public void saveToFile(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tempFile = Files.createTempFile(parent != null ? parent : Path.of("."), "urls-", ".tmp");
        try (BufferedWriter writer = Files.newBufferedWriter(tempFile, StandardCharsets.UTF_8)) {
            for (ShortUrl entry : byCode.values()) {
                String encodedUrl = Base64.getUrlEncoder().encodeToString(
                        entry.originalUrl().getBytes(StandardCharsets.UTF_8));
                String expires = entry.expiresAt() != null ? entry.expiresAt().toString() : "";
                writer.write(String.join("\t",
                        entry.code(),
                        encodedUrl,
                        entry.createdAt().toString(),
                        expires,
                        Long.toString(entry.clicks().get()),
                        Integer.toString(entry.redirectCode())));
                writer.newLine();
            }
        }
        Files.move(tempFile, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Loads links from disk if the file exists and advances the ID counter past existing codes.
     */
    public int loadFromFile(Path file) throws IOException {
        if (!Files.exists(file)) {
            return 0;
        }
        int loaded = 0;
        long maxId = INITIAL_SEQUENCE - 1;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t", -1);
                if (parts.length < 5) {
                    continue;
                }
                String code = parts[0];
                String originalUrl = new String(
                        Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
                Instant createdAt = Instant.parse(parts[2]);
                Instant expiresAt = parts[3].isEmpty() ? null : Instant.parse(parts[3]);
                long clicks = Long.parseLong(parts[4]);
                int redirectCode = parts.length >= 6 ? Integer.parseInt(parts[5]) : 302;

                byCode.put(code, new ShortUrl(code, originalUrl, createdAt, expiresAt, redirectCode, new AtomicLong(clicks)));
                try {
                    maxId = Math.max(maxId, Base62.decode(code));
                } catch (IllegalArgumentException ignored) {
                }
                loaded++;
            }
        }
        final long nextSeq = maxId + 1;
        idSequence.updateAndGet(current -> Math.max(current, nextSeq));
        return loaded;
    }
}
