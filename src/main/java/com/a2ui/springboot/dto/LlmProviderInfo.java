package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Public metadata for a configured LLM provider (never exposes API keys)")
public record LlmProviderInfo(
        String id,
        String label,
        LlmProviderType providerType,
        String model,
        boolean configured,
        boolean primary
) {
}
