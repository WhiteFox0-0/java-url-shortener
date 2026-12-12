package com.urlshortener.exception;

/**
 * Thrown when a caller supplies a blank, malformed, or unsupported URL.
 */
public class InvalidUrlException extends RuntimeException {
    public InvalidUrlException(String message) {
        super(message);
    }

    public InvalidUrlException(String message, Throwable cause) {
        super(message, cause);
    }
}
