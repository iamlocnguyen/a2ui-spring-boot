package com.a2ui.springboot.entity;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Saved reusable A2UI template snapshot persisted in {@code ui_template}.
 */
public record UiTemplateRecord(
        UUID id,
        String dbKey,
        String name,
        String nameNormalized,
        String canonicalDocumentJson,
        String initialStateJson,
        boolean pinned,
        UUID sourceSessionId,
        UUID sourceMessageId,
        long sourceRevision,
        String clientRequestId,
        Instant createdAt,
        Instant updatedAt
) {
    public UiTemplateRecord {
        Objects.requireNonNull(id, "id must not be null");
        dbKey = (dbKey == null || dbKey.isBlank()) ? "dev" : dbKey.strip();
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(nameNormalized, "nameNormalized must not be null");
        Objects.requireNonNull(canonicalDocumentJson, "canonicalDocumentJson must not be null");
        initialStateJson = (initialStateJson == null || initialStateJson.isBlank()) ? "{}" : initialStateJson;
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
