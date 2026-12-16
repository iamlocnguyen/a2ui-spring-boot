package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * Maps an individual normalized user prompt variation to a {@link SavedUiTemplate} so any
 * matching prompt phrasing resolves immediately via indexed database lookup without calling Gemini.
 */
@Entity
@Table(
        name = "saved_ui_prompts",
        indexes = {
            @Index(
                    name = "uk_saved_ui_prompt_norm",
                    columnList = "normalized_prompt",
                    unique = true),
            @Index(
                    name = "idx_saved_ui_prompt_template",
                    columnList = "template_id")
        })
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class SavedUiPrompt {

    @Id
    private UUID id;

    @Column(name = "template_id", nullable = false)
    private UUID templateId;

    @Column(name = "normalized_prompt", nullable = false, length = 500, unique = true)
    private String normalizedPrompt;

    @Column(name = "prompt_text", nullable = false, length = 500)
    private String promptText;

    /**
     * Creates a prompt variation mapping entry pointing to a saved UI template.
     *
     * @param id primary key
     * @param templateId owning {@link SavedUiTemplate#getId()}
     * @param normalizedPrompt trimmed, whitespace-collapsed lowercase lookup key
     * @param promptText readable prompt phrasing generated or captured at save time
     */
    public SavedUiPrompt(UUID id, UUID templateId, String normalizedPrompt, String promptText) {
        this.id = id;
        this.templateId = templateId;
        this.normalizedPrompt = normalizedPrompt;
        this.promptText = promptText;
    }
}
