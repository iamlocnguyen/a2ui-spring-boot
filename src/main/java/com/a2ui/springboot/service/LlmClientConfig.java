package com.a2ui.springboot.service;

import java.net.URI;

public record LlmClientConfig(
        String baseUrl,
        String apiKey,
        String model,
        int timeoutSeconds,
        int maxTokens,
        PromptMode promptMode
) {
    public LlmClientConfig {
        promptMode = PromptMode.orDefault(promptMode);
    }

    public LlmClientConfig(
            String baseUrl,
            String apiKey,
            String model,
            int timeoutSeconds,
            int maxTokens
    ) {
        this(baseUrl, apiKey, model, timeoutSeconds, maxTokens, PromptMode.COMPACT);
    }
    public boolean isConfigured() {
        return isValidBaseUrl(baseUrl)
                && apiKey != null && !apiKey.isBlank()
                && model != null && !model.isBlank()
                && timeoutSeconds > 0
                && maxTokens > 0;
    }

    public static boolean isValidBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(raw.trim());
            if (uri.getUserInfo() != null) {
                return false;
            }
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return false;
            }
            if ("https".equalsIgnoreCase(scheme)) {
                return true;
            }
            return "http".equalsIgnoreCase(scheme)
                    && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    @Override
    public String toString() {
        return "LlmClientConfig[baseUrl=" + baseUrl
                + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "***")
                + ", model=" + model
                + ", timeoutSeconds=" + timeoutSeconds
                + ", maxTokens=" + maxTokens + "]";
    }
}
