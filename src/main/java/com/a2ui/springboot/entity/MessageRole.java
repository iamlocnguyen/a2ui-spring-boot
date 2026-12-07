package com.a2ui.springboot.entity;

import com.fasterxml.jackson.annotation.JsonValue;

public enum MessageRole {

    USER("user"),
    AI("ai");

    private final String value;

    MessageRole(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    public String toOpenAiRole() {
        return this == AI ? "assistant" : "user";
    }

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
