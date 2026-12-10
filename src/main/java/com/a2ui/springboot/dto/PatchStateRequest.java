package com.a2ui.springboot.dto;

import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.JsonNode;

/**
 * Request body for {@code PATCH /api/chat-sessions/{sessionId}/messages/{messageId}/state}.
 * Applies an RFC 7386 JSON Merge Patch onto the stored {@code chat_state} object.
 *
 * @param baseVersion expected current state version for optimistic locking
 * @param patch JSON object merged recursively into the stored state ({@code null} deletes keys)
 */
public record PatchStateRequest(
        @NotNull(message = "baseVersion không được để trống") Long baseVersion,
        @NotNull(message = "Nội dung patch không được để trống") JsonNode patch) {
}
