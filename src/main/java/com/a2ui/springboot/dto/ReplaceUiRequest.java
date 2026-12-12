package com.a2ui.springboot.dto;

import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.JsonNode;

/**
 * Request body for {@code PUT /api/chat-sessions/{sessionId}/messages/{messageId}/ui}.
 *
 * @param ui full flat adjacency-map UI JSON to store
 */
public record ReplaceUiRequest(
        @NotNull(message = "Nội dung ui không được để trống") JsonNode ui) {
}
