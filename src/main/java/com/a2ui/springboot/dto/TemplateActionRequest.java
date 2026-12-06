package com.a2ui.springboot.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;

public record TemplateActionRequest(
        @NotBlank @Size(max = 64) String buttonId,
        Map<String, Object> values
) {
}
