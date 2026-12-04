package com.a2ui.springboot.service;

import java.util.List;
import tools.jackson.databind.JsonNode;

public interface LlmClient {

    boolean isConfigured();

    JsonNode generateA2ui(List<String> recentContext, String prompt, String repairFeedback);

    default JsonNode generateWithPrompts(String systemPrompt, String userPrompt) {
        throw new LlmException(LlmException.ErrorCode.NOT_CONFIGURED, "Prompt-based LLM call is not implemented");
    }
}
