package com.a2ui.springboot.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/**
 * Declarative UI action triggered by tapping an interactive button on the active {@code chat_ui}
 * surface. Carries the client's latest form state so Phase 1 can persist state and record the user
 * turn atomically before invoking the LLM.
 *
 * @param messageId identifier of the active AI message owning the UI surface
 * @param sourceComponentId node ID of the button inside {@code ui.nodes} that triggered the action
 * @param name declared action name matching the node's {@code action.name} (or fallback label)
 * @param state latest JSON state object from the client UI at click time
 * @param payload optional static payload attached to the button node's {@code action.payload}
 */
public record UiActionRequest(
        @NotNull(message = "action.messageId không được để trống")
        UUID messageId,
        @NotBlank(message = "action.sourceComponentId không được để trống")
        String sourceComponentId,
        @NotBlank(message = "action.name không được để trống")
        String name,
        @NotNull(message = "action.state không được để trống")
        JsonNode state,
        JsonNode payload) {
}
