package com.a2ui.springboot.dto;

import jakarta.validation.constraints.Size;
import java.util.UUID;

public record SaveUiTemplateRequest(
        @Size(max = 120) String name,
        UUID messageId,
        Boolean pin
) {
}
