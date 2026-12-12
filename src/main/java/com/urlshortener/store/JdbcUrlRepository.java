package com.urlshortener.store;

import com.urlshortener.analytics.ClickAnalytics;
import com.urlshortener.analytics.ClickEvent;
import com.urlshortener.model.ShortUrl;
import com.urlshortener.util.Base62;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * JDBC-backed repository using parameterized SQL and per-shard ReadWriteLock concurrency.
 * Configured for SQLite (WAL mode) by default, using standard SQL compatible with PostgreSQL.
 */
public class JdbcUrlRepository implements UrlRepository {

    private static final String CREATE_TABLE_SQL = """
            CREATE TABLE IF NOT EXISTS short_urls (
                code VARCHAR(32) PRIMARY KEY,
                original_url TEXT NOT NULL,
                created_at TEXT NOT NULL,
                expires_at TEXT,
                redirect_code INTEGER NOT NULL DEFAULT 302,
                clicks BIGINT NOT NULL DEFAULT 0
            )
            """;
    private static final String CREATE_INDEX_SQL =
            "CREATE INDEX IF NOT EXISTS idx_short_urls_expires_at ON short_urls (expires_at)";
    private static final String CREATE_CLICK_EVENTS_SQL = """
            CREATE TABLE IF NOT EXISTS click_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                code VARCHAR(32) NOT NULL,
                ts BIGINT NOT NULL,
                referrer VARCHAR(255),
                device VARCHAR(16) NOT NULL
            )
            """;
    private static final String CREATE_CLICK_EVENTS_INDEX_SQL =
            "CREATE INDEX IF NOT EXISTS idx_click_events_code_ts ON click_events (code, ts)";
    private static final DateTimeFormatter HOUR_LABEL =
            DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY_HOUR_LABEL =
            DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.ENGLISH).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY_LABEL =
            DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH).withZone(ZoneOffset.UTC);

    private final String jdbcUrl;
    private final String shardName;
    private final ReentrantReadWriteLock rwLock = new ReentrantReadWriteLock();
    private final AtomicLong idSequence;

    public static JdbcUrlRepository sqlite(Path dbFile, String shardName) {
        try {
            Path parent = dbFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create database directory for " + dbFile, e);
        }
        return new JdbcUrlRepository("jdbc:sqlite:" + dbFile.toAbsolutePath(), shardName);
    }

    public JdbcUrlRepository(String jdbcUrl, String shardName) {
        this.jdbcUrl = Objects.requireNonNull(jdbcUrl, "jdbcUrl must not be null");
        this.shardName = Objects.requireNonNull(shardName, "shardName must not be null");
        initSchema();
        this.idSequence = new AtomicLong(Math.max(1000L, maxNumericId() + 1));
    }

    private void initSchema() {
        rwLock.writeLock().lock();
        try (Connection conn = openConnection(); Statement stmt = conn.createStatement()) {
            if (jdbcUrl.startsWith("jdbc:sqlite:")) {
                stmt.execute("PRAGMA journal_mode=WAL");
                stmt.execute("PRAGMA synchronous=NORMAL");
                stmt.execute("PRAGMA busy_timeout=5000");
            }
            stmt.execute(CREATE_TABLE_SQL);
            stmt.execute(CREATE_INDEX_SQL);
            stmt.execute(CREATE_CLICK_EVENTS_SQL);
            stmt.execute(CREATE_CLICK_EVENTS_INDEX_SQL);
            ensureRedirectCodeColumn(conn, stmt);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize schema for " + shardName, e);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    private static void ensureRedirectCodeColumn(Connection conn, Statement stmt) throws SQLException {
        try (ResultSet rs = conn.getMetaData().getColumns(null, null, "short_urls", "redirect_code")) {
            if (!rs.next()) {
                stmt.execute("ALTER TABLE short_urls ADD COLUMN redirect_code INTEGER NOT NULL DEFAULT 302");
            }
        }
    }

    private Connection openConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl);
    }

    @Override
    public long nextId() {
        return idSequence.getAndIncrement();
    }

    @Override
    public void save(ShortUrl shortUrl) {
        String sql = """
                INSERT INTO short_urls (code, original_url, created_at, expires_at, redirect_code, clicks)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(code) DO UPDATE SET
                    original_url = excluded.original_url,
                    created_at = excluded.created_at,
                    expires_at = excluded.expires_at,
                    redirect_code = excluded.redirect_code,
                    clicks = excluded.clicks
                """;
        rwLock.writeLock().lock();
        try (Connection conn = openConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, shortUrl.code());
            ps.setString(2, shortUrl.originalUrl());
            ps.setString(3, shortUrl.createdAt().toString());
            ps.setString(4, shortUrl.expiresAt() != null ? shortUrl.expiresAt().toString() : null);
            ps.setInt(5, shortUrl.redirectCode());
            ps.setLong(6, shortUrl.clicks().get());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to save short URL " + shortUrl.code(), e);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    @Override
    public Optional<ShortUrl> findByCode(String code) {
        String sql = "SELECT code, original_url, created_at, expires_at, redirect_code, clicks FROM short_urls WHERE code = ?";
        rwLock.readLock().lock();
        try (Connection conn = openConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, code);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to query short URL " + code, e);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    @Override
    public void incrementClicks(String code) {
        String sql = "UPDATE short_urls SET clicks = clicks + 1 WHERE code = ?";
        rwLock.writeLock().lock();
        try (Connection conn = openConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, code);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to increment clicks for " + code, e);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    @Override
    public void recordClickEvents(List<ClickEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO click_events (code, ts, referrer, device) VALUES (?, ?, ?, ?)";
        rwLock.writeLock().lock();
        try (Connection conn = openConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (ClickEvent event : events) {
                    ps.setString(1, event.code());
                    ps.setLong(2, event.occurredAt().toEpochMilli());
                    ps.setString(3, ClickEvent.referrerName(event.referer()));
                    ps.setString(4, ClickEvent.classifyDevice(event.userAgent()));
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record click events in " + shardName, e);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    @Override
    public ClickAnalytics clickAnalytics(String code, String range,
                                         long sinceMillis, long untilMillis, long bucketMillis) {
        long bucket = Math.max(1L, bucketMillis);
        Instant since = Instant.ofEpochMilli(sinceMillis);
        Instant until = Instant.ofEpochMilli(untilMillis);
        Map<Long, Long> counts = new HashMap<>();

        rwLock.readLock().lock();
        try (Connection conn = openConnection()) {
            String bucketSql = """
                    SELECT (ts / ?) * ? AS bucket, COUNT(*) AS clicks
                    FROM click_events
                    WHERE code = ? AND ts >= ? AND ts <= ?
                    GROUP BY bucket
                    ORDER BY bucket
                    """;
            try (PreparedStatement ps = conn.prepareStatement(bucketSql)) {
                ps.setLong(1, bucket);
                ps.setLong(2, bucket);
                ps.setString(3, code);
                ps.setLong(4, sinceMillis);
                ps.setLong(5, untilMillis);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        counts.put(rs.getLong(1), rs.getLong(2));
                    }
                }
            }

            List<ClickAnalytics.Tally> referrers =
                    tally(conn, "COALESCE(NULLIF(referrer, ''), 'direct')", code, sinceMillis, untilMillis, 8);
            List<ClickAnalytics.Tally> devices =
                    tally(conn, "COALESCE(NULLIF(device, ''), 'unknown')", code, sinceMillis, untilMillis, 6);

            long first = (sinceMillis / bucket) * bucket;
            long last = (untilMillis / bucket) * bucket;
            long maxBuckets = 120L;
            if ((last - first) / bucket + 1 > maxBuckets) {
                first = last - (maxBuckets - 1) * bucket;
            }

            DateTimeFormatter formatter = bucket <= 3_600_000L ? HOUR_LABEL
                    : bucket < 86_400_000L ? DAY_HOUR_LABEL : DAY_LABEL;
            List<ClickAnalytics.Bucket> buckets = new ArrayList<>();
            long total = 0L;
            for (long start = first; start <= last; start += bucket) {
                long clicks = counts.getOrDefault(start, 0L);
                total += clicks;
                Instant at = Instant.ofEpochMilli(start);
                buckets.add(new ClickAnalytics.Bucket(at, formatter.format(at), clicks));
            }
            return new ClickAnalytics(code, range, since, until, total, buckets, referrers, devices);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to aggregate click analytics for " + code, e);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private static List<ClickAnalytics.Tally> tally(Connection conn, String expression, String code,
                                                    long sinceMillis, long untilMillis, int limit)
            throws SQLException {
        String sql = "SELECT " + expression + " AS name, COUNT(*) AS clicks FROM click_events"
                + " WHERE code = ? AND ts >= ? AND ts <= ? GROUP BY name"
                + " ORDER BY clicks DESC, name LIMIT ?";
        List<ClickAnalytics.Tally> tallies = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, code);
            ps.setLong(2, sinceMillis);
            ps.setLong(3, untilMillis);
            ps.setInt(4, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tallies.add(new ClickAnalytics.Tally(rs.getString(1), rs.getLong(2)));
                }
            }
        }
        return tallies;
    }

    @Override
    public Collection<ShortUrl> findAll() {
        String sql = "SELECT code, original_url, created_at, expires_at, redirect_code, clicks FROM short_urls";
        List<ShortUrl> results = new ArrayList<>();
        rwLock.readLock().lock();
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                results.add(mapRow(rs));
            }
            return results;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list short URLs from " + shardName, e);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    @Override
    public boolean deleteByCode(String code) {
        String sql = "DELETE FROM short_urls WHERE code = ?";
        rwLock.writeLock().lock();
        try (Connection conn = openConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, code);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete short URL " + code, e);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    @Override
    public int deleteExpired(Instant now) {
        String sql = "DELETE FROM short_urls WHERE expires_at IS NOT NULL AND expires_at <= ?";
        rwLock.writeLock().lock();
        try (Connection conn = openConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now.toString());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to clean up expired URLs in " + shardName, e);
        } finally {
            rwLock.writeLock().unlock();
        }
    }

    @Override
    public long maxNumericId() {
        String sql = "SELECT code FROM short_urls";
        long maxId = 0L;
        rwLock.readLock().lock();
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                try {
                    maxId = Math.max(maxId, Base62.decode(rs.getString(1)));
                } catch (IllegalArgumentException ignored) {
                }
            }
            return maxId;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to scan max ID in " + shardName, e);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    @Override
    public Map<String, Long> shardCounts() {
        String sql = "SELECT COUNT(*) FROM short_urls";
        rwLock.readLock().lock();
        try (Connection conn = openConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            long count = rs.next() ? rs.getLong(1) : 0L;
            return Map.of(shardName, count);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count rows in " + shardName, e);
        } finally {
            rwLock.readLock().unlock();
        }
    }

    private static ShortUrl mapRow(ResultSet rs) throws SQLException {
        String code = rs.getString("code");
        String originalUrl = rs.getString("original_url");
        Instant createdAt = Instant.parse(rs.getString("created_at"));
        String rawExpires = rs.getString("expires_at");
        Instant expiresAt = rawExpires != null ? Instant.parse(rawExpires) : null;
        int redirectCode = rs.getInt("redirect_code");
        if (redirectCode != 301 && redirectCode != 302) {
            redirectCode = 302;
        }
        long clicks = rs.getLong("clicks");
        return new ShortUrl(code, originalUrl, createdAt, expiresAt, redirectCode, new AtomicLong(clicks));
    }
}
