package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Response returned when saving a reusable variable-bound UI template via
 * {@code POST /api/chat-sessions/{sessionId}/messages/{messageId}/save-ui}.
 *
 * @param id saved template identifier
 * @param sourceMessageId AI message identifier whose UI was saved
 * @param prompt original user prompt bound to this template
 * @param normalizedPrompt primary normalized lookup key
 * @param prompts all matching prompt variations generated and saved for this template
 * @param hasLiveQuery {@code true} if replaying this template hydrates live DB variables via SQL
 * @param updatedAt timestamp when the template was saved or updated
 */
public record SavedUiResponse(
        UUID id,
        UUID sourceMessageId,
        String prompt,
        String normalizedPrompt,
        List<String> prompts,
        boolean hasLiveQuery,
        Instant updatedAt) {
}
