package com.a2ui.springboot.dto;

import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.JsonNode;

/**
 * Request body for {@code PUT /api/chat-sessions/{sessionId}/messages/{messageId}/state}.
 * Replaces the entire {@code chat_state} JSON object atomically.
 *
 * @param baseVersion expected current state version for optimistic locking
 * @param state full JSON object representing the new state
 */
public record ReplaceStateRequest(
        @NotNull(message = "baseVersion không được để trống") Long baseVersion,
        @NotNull(message = "Nội dung state không được để trống") JsonNode state) {
}
