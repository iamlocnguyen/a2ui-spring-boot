package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;

@Schema(description = "Request payload when submitting an A2UI surface button action")
public record SubmitUiActionRequest(
        @Schema(description = "ID of the clicked Button in the A2UI surface", example = "submit_btn")
        @NotBlank(message = "buttonId must not be blank")
        @Size(max = 32, message = "buttonId must be at most 32 characters")
        String buttonId,

        @Schema(description = "Map of input component id or stateKey to typed value (string, boolean, or number)")
        Map<String, Object> values,

        @Schema(description = "Optional expected surface revision for optimistic concurrency")
        @Min(value = 0, message = "baseRevision must be >= 0")
        Long baseRevision
) {
    public SubmitUiActionRequest(String buttonId, Map<String, Object> values) {
        this(buttonId, values, null);
    }
}
