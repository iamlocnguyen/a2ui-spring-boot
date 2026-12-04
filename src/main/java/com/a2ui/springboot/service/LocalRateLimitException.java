package com.a2ui.springboot.service;

public class LocalRateLimitException extends RuntimeException {
    private final int retryAfterSeconds;

    public LocalRateLimitException(String message, int retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
