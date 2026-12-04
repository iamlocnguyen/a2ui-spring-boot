package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;

@Schema(description = "Request payload for state-only updates (normal chat or direct state sync) without sending the UI tree")
public record StateUpdateRequest(
        @Schema(description = "Expected surface revision on client", example = "0")
        @NotNull(message = "baseRevision is required")
        @Min(value = 0, message = "baseRevision must be >= 0")
        Long baseRevision,

        @Schema(description = "Optional natural-language state update request when chatting against a surface")
        @Size(max = 2000, message = "prompt must be at most 2000 characters")
        String prompt,

        @Schema(description = "Optional direct flat key-value state delta (null value means unset)")
        Map<String, Object> statePatch,

        @Schema(description = "Optional current client state values for LLM context when prompt is used")
        Map<String, Object> state
) {
}
