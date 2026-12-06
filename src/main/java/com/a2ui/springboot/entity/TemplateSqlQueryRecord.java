package com.a2ui.springboot.entity;

import java.util.Objects;
import java.util.UUID;

/**
 * Server-owned read-only SQL query attached to a saved {@link UiTemplateRecord}.
 */
public record TemplateSqlQueryRecord(
        UUID templateId,
        String queryKey,
        String dbKey,
        String sqlText,
        String title
) {
    public TemplateSqlQueryRecord {
        Objects.requireNonNull(templateId, "templateId must not be null");
        queryKey = (queryKey == null || queryKey.isBlank()) ? "q1" : queryKey.strip();
        dbKey = (dbKey == null || dbKey.isBlank()) ? "dev" : dbKey.strip();
        Objects.requireNonNull(sqlText, "sqlText must not be null");
        title = title == null ? "" : title;
    }
}
