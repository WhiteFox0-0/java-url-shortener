package com.urlshortener.analytics;

import java.time.Instant;

public record ClickEvent(
        String code,
        Instant occurredAt,
        String userAgent,
        String referer,
        String clientIp
) {

    private static final String[] BOT_MARKERS = {
            "bot", "spider", "crawl", "preview", "curl", "wget", "headless"
    };

    public static String referrerName(String referer) {
        if (referer == null || referer.isBlank()) {
            return "direct";
        }
        try {
            String host = java.net.URI.create(referer.trim()).getHost();
            if (host == null || host.isBlank()) {
                return "other";
            }
            return host.startsWith("www.") ? host.substring(4) : host;
        } catch (IllegalArgumentException e) {
            return "other";
        }
    }

    public static String classifyDevice(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return "unknown";
        }
        String ua = userAgent.toLowerCase();
        for (String marker : BOT_MARKERS) {
            if (ua.contains(marker)) {
                return "bot";
            }
        }
        if (ua.contains("ipad") || ua.contains("tablet")) {
            return "tablet";
        }
        if (ua.contains("mobi") || ua.contains("android") || ua.contains("iphone")) {
            return "mobile";
        }
        return "desktop";
    }
}
