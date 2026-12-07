package com.a2ui.springboot.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "a2ui.llm")
public record LlmProperties(
        String baseUrl,
        String apiKey,
        String model,
        Duration connectTimeout,
        Duration readTimeout,
        int historyLimit,
        int maxContextChars,
        int maxResponseChars,
        Integer maxTokens,
        String systemPrompt) {

    public LlmProperties {
        if (connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero()) {
            connectTimeout = Duration.ofSeconds(3);
        }
        if (readTimeout == null || readTimeout.isNegative() || readTimeout.isZero()) {
            readTimeout = Duration.ofSeconds(30);
        }
        if (historyLimit <= 0) {
            historyLimit = 20;
        }
        if (maxContextChars <= 0) {
            maxContextChars = 12_000;
        }
        if (maxResponseChars <= 0) {
            maxResponseChars = 8_000;
        }
        if (systemPrompt == null || systemPrompt.isBlank()) {
            systemPrompt = "Bạn là trợ lý AI hữu ích. Trả lời rõ ràng, ngắn gọn, đúng trọng tâm và cùng ngôn ngữ với người dùng.";
        }
    }

    public boolean isConfigured() {
        return isNotBlank(baseUrl) && isNotBlank(apiKey) && isNotBlank(model);
    }

    public String chatCompletionsUrl() {
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + "/chat/completions";
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
