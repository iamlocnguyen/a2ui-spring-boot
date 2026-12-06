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
        Instant createdAt,
        String dbKey
) {
    public SqlQueryRecord {
        Objects.requireNonNull(surfaceMessageId, "surfaceMessageId must not be null");
        queryKey = (queryKey == null || queryKey.isBlank()) ? "q1" : queryKey.strip();
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        Objects.requireNonNull(sqlText, "sqlText must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        dbKey = (dbKey == null || dbKey.isBlank()) ? "dev" : dbKey.strip();
    }

    public SqlQueryRecord(
            UUID surfaceMessageId,
            String queryKey,
            UUID sessionId,
            String sqlText,
            String title,
            Instant createdAt
    ) {
        this(surfaceMessageId, queryKey, sessionId, sqlText, title, createdAt, "dev");
    }

    public static SqlQueryRecord create(
            UUID surfaceMessageId,
            UUID sessionId,
            String sqlText,
            String title,
            Instant createdAt
    ) {
        return new SqlQueryRecord(surfaceMessageId, "q1", sessionId, sqlText, title, createdAt, "dev");
    }

    public static SqlQueryRecord create(
            UUID surfaceMessageId,
            String queryKey,
            UUID sessionId,
            String sqlText,
            String title,
            Instant createdAt
    ) {
        return new SqlQueryRecord(surfaceMessageId, queryKey, sessionId, sqlText, title, createdAt, "dev");
    }

    public static SqlQueryRecord create(
            UUID surfaceMessageId,
            String queryKey,
            UUID sessionId,
            String sqlText,
            String title,
            Instant createdAt,
            String dbKey
    ) {
        return new SqlQueryRecord(surfaceMessageId, queryKey, sessionId, sqlText, title, createdAt, dbKey);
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

    public String getDbKey() {
        return dbKey;
    }
}
