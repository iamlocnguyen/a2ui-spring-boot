package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * REST response payload for a {@code chat_ui} record attached to an AI message.
 *
 * @param messageId identifier of the owning AI message
 * @param version optimistic-lock version of the UI layout
 * @param ui validated flat adjacency-map UI JSON
 * @param updatedAt last modification timestamp
 */
public record UiResponse(UUID messageId, long version, JsonNode ui, Instant updatedAt) {
}
