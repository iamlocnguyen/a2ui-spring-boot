package com.a2ui.springboot.entity;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-owned parameterized DML write action attached to a saved {@link UiTemplateRecord}.
 */
public record TemplateSqlWriteActionRecord(
        UUID templateId,
        String actionKey,
        String dbKey,
        String sqlText,
        List<String> paramNames
) {
    public TemplateSqlWriteActionRecord {
        Objects.requireNonNull(templateId, "templateId must not be null");
        actionKey = (actionKey == null || actionKey.isBlank()) ? "w1" : actionKey.strip();
        dbKey = (dbKey == null || dbKey.isBlank()) ? "dev" : dbKey.strip();
        Objects.requireNonNull(sqlText, "sqlText must not be null");
        paramNames = paramNames == null ? List.of() : List.copyOf(paramNames);
    }
}
