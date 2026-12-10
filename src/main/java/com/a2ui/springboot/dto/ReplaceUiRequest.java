package com.a2ui.springboot.dto;

import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.JsonNode;

/**
 * Request body for {@code PUT /api/chat-sessions/{sessionId}/messages/{messageId}/ui}.
 *
 * <p>When creating a UI for the first time, {@code baseVersion} may be omitted ({@code null}).
 * When replacing an existing UI, {@code baseVersion} is required and must match the stored version.
 *
 * @param baseVersion expected current UI version when replacing an existing UI (nullable on create)
 * @param ui full flat adjacency-map UI JSON to store
 */
public record ReplaceUiRequest(
        Long baseVersion,
        @NotNull(message = "Nội dung ui không được để trống") JsonNode ui) {
}
