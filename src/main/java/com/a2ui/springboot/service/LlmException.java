package com.a2ui.springboot.service;

public class LlmException extends RuntimeException {

    public enum ErrorCode {
        NOT_CONFIGURED,
        INVALID_OUTPUT,
        UNAVAILABLE,
        RATE_LIMITED,
        TIMEOUT
    }

    private final ErrorCode errorCode;
    private final Integer retryAfterSeconds;

    public LlmException(ErrorCode errorCode, String message) {
        this(errorCode, message, null, null);
    }

    public LlmException(ErrorCode errorCode, String message, Integer retryAfterSeconds, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public Integer getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
