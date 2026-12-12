package com.urlshortener.exception;

/**
 * Thrown when a short code cannot be resolved because it does not exist or has expired.
 */
public class LinkUnavailableException extends RuntimeException {

    public enum Reason {
        NOT_FOUND,
        EXPIRED
    }

    private final Reason reason;

    public LinkUnavailableException(String code, Reason reason) {
        super(reason == Reason.EXPIRED
                ? "Short URL has expired: " + code
                : "Short URL not found: " + code);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
