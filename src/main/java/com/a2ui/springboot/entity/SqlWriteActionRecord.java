package com.a2ui.springboot.entity;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-owned parameterized DML write definition bound to a generated UiSurface button action.
 */
public record SqlWriteActionRecord(
        UUID surfaceMessageId,
        String actionKey,
        UUID sessionId,
        String dbKey,
        String sqlText,
        List<String> paramNames,
        Instant createdAt
) {
    public SqlWriteActionRecord {
        Objects.requireNonNull(surfaceMessageId, "surfaceMessageId must not be null");
        actionKey = (actionKey == null || actionKey.isBlank()) ? "w1" : actionKey.strip();
        Objects.requireNonNull(sessionId, "sessionId must not be null");
        dbKey = (dbKey == null || dbKey.isBlank()) ? "dev" : dbKey.strip();
        Objects.requireNonNull(sqlText, "sqlText must not be null");
        paramNames = paramNames == null ? List.of() : List.copyOf(paramNames);
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    public static SqlWriteActionRecord create(
            UUID surfaceMessageId,
            String actionKey,
            UUID sessionId,
            String dbKey,
            String sqlText,
            List<String> paramNames,
            Instant createdAt
    ) {
        return new SqlWriteActionRecord(surfaceMessageId, actionKey, sessionId, dbKey, sqlText, paramNames, createdAt);
    }
}
