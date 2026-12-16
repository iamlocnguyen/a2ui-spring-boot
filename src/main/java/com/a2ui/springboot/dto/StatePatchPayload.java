package com.a2ui.springboot.dto;

import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Incremental RFC 7386 JSON Merge Patch payload for {@code chat_state}, emitted when only a subset
 * of state keys was added, updated, or deleted.
 *
 * @param messageId identifier of the active AI message owning {@code chat_state}
 * @param patch validated RFC 7386 JSON Merge Patch object ({@code null} values delete keys)
 */
public record StatePatchPayload(
        UUID messageId,
        JsonNode patch) {
}
