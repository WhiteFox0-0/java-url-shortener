package com.urlshortener.exception;

/**
 * Thrown when a requested custom short code is already in use.
 */
public class DuplicateAliasException extends RuntimeException {
    public DuplicateAliasException(String code) {
        super("Short code already exists: " + code);
    }
}
