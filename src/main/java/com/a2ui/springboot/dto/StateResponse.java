package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * REST response payload for a {@code chat_state} record paired 1-to-1 with a {@code chat_ui}.
 *
 * @param messageId shared identifier of the owning AI message and UI
 * @param version optimistic-lock version of the dynamic state
 * @param state validated JSON object holding live user/application state
 * @param updatedAt last modification timestamp
 */
public record StateResponse(UUID messageId, long version, JsonNode state, Instant updatedAt) {
}
