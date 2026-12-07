package com.a2ui.springboot.entity;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Identifies the author of a persisted chat message ({@code "user"} or {@code "ai"}).
 */
public enum MessageRole {

    USER("user"),
    AI("ai");

    private final String value;

    MessageRole(String value) {
        this.value = value;
    }

    /**
     * Returns the serialized lowercase string stored in PostgreSQL and exposed in REST JSON.
     *
     * @return {@code "user"} or {@code "ai"}
     */
    @JsonValue
    public String value() {
        return value;
    }

    /**
     * Converts a persisted role string back to {@link MessageRole}.
     *
     * @param raw database column value (nullable)
     * @return matching {@link MessageRole}, or {@code null} if {@code raw} is {@code null}
     * @throws IllegalStateException if {@code raw} is not a recognized role
     */
    public static MessageRole fromValue(String raw) {
        if (raw == null) {
            return null;
        }
        return switch (raw.trim().toLowerCase()) {
            case "user" -> USER;
            case "ai" -> AI;
            default -> throw new IllegalStateException("Unknown message role in database: " + raw);
        };
    }
}
