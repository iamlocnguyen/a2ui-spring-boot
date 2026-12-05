package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.LlmProviderType;
import java.net.URI;

public record LlmClientConfig(
        String id,
        String label,
        LlmProviderType providerType,
        String baseUrl,
        String apiKey,
        String model,
        boolean supportsJsonMode,
        int timeoutSeconds,
        int maxTokens,
        PromptMode promptMode,
        boolean enabled
) {
    public LlmClientConfig {
        id = (id == null || id.isBlank()) ? "default" : id.trim();
        label = (label == null || label.isBlank()) ? (model != null && !model.isBlank() ? model.trim() : id) : label.trim();
        providerType = providerType != null ? providerType : LlmProviderType.OPENAI_COMPATIBLE;
        promptMode = PromptMode.orDefault(promptMode);
    }

    public LlmClientConfig(
            String baseUrl,
            String apiKey,
            String model,
            int timeoutSeconds,
            int maxTokens,
            PromptMode promptMode
    ) {
        this(
                "default",
                model,
                LlmProviderType.OPENAI_COMPATIBLE,
                baseUrl,
                apiKey,
                model,
                true,
                timeoutSeconds,
                maxTokens,
                promptMode,
                true
        );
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
        boolean hasKeyOrLocal = (apiKey != null && !apiKey.isBlank()) || isLocalEndpoint(baseUrl);
        return enabled
                && isValidBaseUrl(baseUrl)
                && hasKeyOrLocal
                && model != null && !model.isBlank()
                && timeoutSeconds > 0
                && maxTokens > 0;
    }

    public static boolean isLocalEndpoint(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            URI uri = URI.create(raw.trim());
            String host = uri.getHost();
            return host != null && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host));
        } catch (IllegalArgumentException ex) {
            return false;
        }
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
        return "LlmClientConfig[id=" + id
                + ", providerType=" + providerType
                + ", baseUrl=" + baseUrl
                + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "***")
                + ", model=" + model
                + ", timeoutSeconds=" + timeoutSeconds
                + ", maxTokens=" + maxTokens + "]";
    }
}
