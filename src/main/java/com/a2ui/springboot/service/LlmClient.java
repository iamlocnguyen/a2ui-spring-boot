package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.LlmProviderInfo;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.JsonNode;

public interface LlmClient {

    boolean isConfigured();

    JsonNode generateA2ui(List<String> recentContext, String prompt, String repairFeedback);

    default JsonNode generateWithPrompts(String systemPrompt, String userPrompt) {
        throw new LlmException(LlmException.ErrorCode.NOT_CONFIGURED, "Prompt-based LLM call is not implemented");
    }

    default JsonNode generateWithPrompts(String systemPrompt, String userPrompt, Duration timeout) {
        return generateWithPrompts(systemPrompt, userPrompt);
    }

    default JsonNode generateWithPrompts(
            String systemPrompt,
            String userPrompt,
            Duration timeout,
            String llmId
    ) {
        return generateWithPrompts(systemPrompt, userPrompt, timeout);
    }

    default List<LlmProviderInfo> availableProviders() {
        return List.of();
    }

    default PromptMode promptModeFor(String llmId) {
        return PromptMode.COMPACT;
    }

    default String resolveModelName(String llmId) {
        return null;
    }
}
