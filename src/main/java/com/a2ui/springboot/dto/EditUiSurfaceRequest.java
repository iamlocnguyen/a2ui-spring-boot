package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.Map;

@Schema(description = "Request payload for targeted /edit updates on an existing A2UI surface")
public record EditUiSurfaceRequest(
        @Schema(description = "Natural-language edit instruction targeting the UI surface")
        @NotBlank(message = "prompt must not be blank")
        @Size(max = 2000, message = "prompt must be at most 2000 characters")
        String prompt,

        @Schema(description = "Expected surface revision on client", example = "0")
        @NotNull(message = "baseRevision is required")
        @Min(value = 0, message = "baseRevision must be >= 0")
        Long baseRevision,

        @Schema(description = "Optional target component node id inside the surface", example = "status_badge")
        @Size(max = 32, message = "targetId must be at most 32 characters")
        String targetId,

        @Schema(description = "Optional current state values to provide context without sending the UI tree")
        Map<String, Object> state
) {
}
