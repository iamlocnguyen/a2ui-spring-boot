package com.a2ui.springboot.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Safe error code and message without internal details")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UiErrorResponse(
        String code,
        String message,
        Long currentRevision
) {
    public UiErrorResponse(String code, String message) {
        this(code, message, null);
    }
}
