package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Pair of user prompt message and assistant A2UI message")
public record GenerateUiResponse(
        ChatMessageResponse userMessage,
        ChatMessageResponse assistantMessage
) {
}
