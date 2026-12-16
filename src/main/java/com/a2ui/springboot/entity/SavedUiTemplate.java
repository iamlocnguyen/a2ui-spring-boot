package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * Stores a reusable variable-bound UI template saved by the user, keyed by normalized prompt so
 * future identical prompts replay the same layout with live database variables.
 */
@Entity
@Table(
        name = "saved_ui_templates",
        indexes = @Index(
                name = "uk_saved_ui_normalized_prompt",
                columnList = "normalized_prompt",
                unique = true))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SavedUiTemplate {

    @Id
    private UUID id;

    @Column(name = "normalized_prompt", nullable = false, length = 500, unique = true)
    private String normalizedPrompt;

    @Column(name = "original_prompt", nullable = false, length = 2000)
    private String originalPrompt;

    @Column(name = "ui_json", nullable = false, columnDefinition = "TEXT")
    private String uiJson;

    @Column(name = "source_db_key", length = 32)
    private String sourceDbKey;

    @Column(name = "source_sql", columnDefinition = "TEXT")
    private String sourceSql;

    @Column(name = "source_bind_key", length = 120)
    private String sourceBindKey;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * Creates a new saved UI template.
     *
     * @param id template primary key
     * @param normalizedPrompt trimmed, whitespace-collapsed lowercase prompt key
     * @param originalPrompt original user prompt text
     * @param uiJson canonical flat {@code chat_ui} JSON (variable-bound layout only)
     * @param sourceDbKey optional user DB key ({@code retail}, {@code hr}, or {@code clinic})
     * @param sourceSql optional validated {@code SELECT} query for live variable hydration
     * @param sourceBindKey optional state key bound to query rows (defaults to {@code rows})
     * @param updatedAt save timestamp
     */
    public SavedUiTemplate(
            UUID id,
            String normalizedPrompt,
            String originalPrompt,
            String uiJson,
            String sourceDbKey,
            String sourceSql,
            String sourceBindKey,
            Instant updatedAt) {
        this.id = id;
        this.normalizedPrompt = normalizedPrompt;
        this.originalPrompt = originalPrompt;
        this.uiJson = uiJson;
        this.sourceDbKey = sourceDbKey;
        this.sourceSql = sourceSql;
        this.sourceBindKey = sourceBindKey;
        this.updatedAt = updatedAt;
    }

    /**
     * Overwrites an existing template matched by the same normalized prompt.
     *
     * @param originalPrompt latest original prompt phrasing
     * @param uiJson latest canonical flat {@code chat_ui} JSON
     * @param sourceDbKey optional user DB key
     * @param sourceSql optional validated {@code SELECT} query
     * @param sourceBindKey optional state key for query rows
     * @param updatedAt update timestamp
     */
    public void updateTemplate(
            String originalPrompt,
            String uiJson,
            String sourceDbKey,
            String sourceSql,
            String sourceBindKey,
            Instant updatedAt) {
        this.originalPrompt = originalPrompt;
        this.uiJson = uiJson;
        this.sourceDbKey = sourceDbKey;
        this.sourceSql = sourceSql;
        this.sourceBindKey = sourceBindKey;
        this.updatedAt = updatedAt;
    }
}
