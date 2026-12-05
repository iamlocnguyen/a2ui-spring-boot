package com.a2ui.springboot.entity;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-owned SQL query definition associated with a generated SQL UiSurface for safe refresh.
 */
public record SqlQueryRecord(
        UUID surfaceMessageId,
        String queryKey,
        UUID sessionId,
        String sqlText,
        String title,
        Instant createdAt
) {
    public SqlQueryRecord {
        Objects.requireNonNull(surfaceMessageId, "surfaceMessageId must not be null");
        queryKey = (queryKey == null || queryKey.isBlank()) ? "q1" : queryKey.strip();
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        Objects.requireNonNull(sqlText, "sqlText must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    public static SqlQueryRecord create(
            UUID surfaceMessageId,
            UUID sessionId,
            String sqlText,
            String title,
            Instant createdAt
    ) {
        return new SqlQueryRecord(surfaceMessageId, "q1", sessionId, sqlText, title, createdAt);
    }

    public static SqlQueryRecord create(
            UUID surfaceMessageId,
            String queryKey,
            UUID sessionId,
            String sqlText,
            String title,
            Instant createdAt
    ) {
        return new SqlQueryRecord(surfaceMessageId, queryKey, sessionId, sqlText, title, createdAt);
    }

    public UUID getSurfaceMessageId() {
        return surfaceMessageId;
    }

    public String getQueryKey() {
        return queryKey;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public String getSqlText() {
        return sqlText;
    }

    public String getTitle() {
        return title;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
