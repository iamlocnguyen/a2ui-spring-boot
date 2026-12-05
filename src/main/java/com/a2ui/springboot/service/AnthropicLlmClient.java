package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.LlmProviderInfo;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Anthropic Messages API client (/v1/messages) using JDK HttpClient.
 */
public class AnthropicLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(AnthropicLlmClient.class);
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final LlmClientConfig config;
    private final ObjectMapper objectMapper;
    private final A2uiPromptBuilder promptBuilder;
    private final HttpClient httpClient;

    public AnthropicLlmClient(
            LlmClientConfig config,
            ObjectMapper objectMapper,
            A2uiPromptBuilder promptBuilder
    ) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.promptBuilder = promptBuilder;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public boolean isConfigured() {
        return config != null
                && config.isConfigured()
                && config.apiKey() != null
                && !config.apiKey().isBlank();
    }

    @Override
    public List<LlmProviderInfo> availableProviders() {
        if (config == null) {
            return List.of();
        }
        return List.of(new LlmProviderInfo(
                config.id(),
                config.label(),
                config.providerType(),
                config.model(),
                isConfigured(),
                true
        ));
    }

    @Override
    public PromptMode promptModeFor(String llmId) {
        return config != null ? config.promptMode() : PromptMode.COMPACT;
    }

    @Override
    public String resolveModelName(String llmId) {
        return config != null ? config.model() : null;
    }

    @Override
    public JsonNode generateA2ui(List<String> recentContext, String prompt, String repairFeedback) {
        PromptMode mode = config.promptMode();
        return generateWithPrompts(
                promptBuilder.buildSystemPrompt(mode),
                promptBuilder.buildUserPrompt(recentContext, prompt, mode, repairFeedback)
        );
    }

    @Override
    public JsonNode generateWithPrompts(String systemPrompt, String userPrompt) {
        Duration defaultTimeout = Duration.ofSeconds(config != null ? config.timeoutSeconds() : 45);
        return generateWithPrompts(systemPrompt, userPrompt, defaultTimeout);
    }

    @Override
    public JsonNode generateWithPrompts(String systemPrompt, String userPrompt, Duration timeout) {
        if (!isConfigured()) {
            throw new LlmException(ErrorCode.NOT_CONFIGURED, "Anthropic LLM service is not configured");
        }
        Duration configDuration = Duration.ofSeconds(Math.max(1, config.timeoutSeconds()));
        Duration effectiveTimeout = (timeout != null && !timeout.isNegative() && !timeout.isZero()
                && timeout.compareTo(configDuration) < 0)
                ? timeout
                : configDuration;

        String endpoint = buildEndpoint(config.baseUrl());
        String requestBody = buildRequestBody(systemPrompt, userPrompt);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(effectiveTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("x-api-key", config.apiKey().trim())
                .header("anthropic-version", ANTHROPIC_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        String rawBody = LlmHttpTransport.sendAndReadBody(httpClient, request, effectiveTimeout, log);
        return extractContentJson(rawBody);
    }

    private static String buildEndpoint(String baseUrl) {
        String trimmed = LlmHttpTransport.trimTrailingSlashes(baseUrl);
        if (trimmed.endsWith("/messages")) {
            return trimmed;
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/messages";
        }
        return trimmed + "/v1/messages";
    }

    private String buildRequestBody(String systemPrompt, String userPrompt) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", config.model().trim());
        root.put("max_tokens", config.maxTokens());
        root.put("temperature", 0.2);
        root.put("system", systemPrompt);

        ArrayNode messages = objectMapper.createArrayNode();
        ObjectNode usr = objectMapper.createObjectNode();
        usr.put("role", "user");
        usr.put("content", userPrompt);
        messages.add(usr);
        root.set("messages", messages);

        return objectMapper.writeValueAsString(root);
    }

    private JsonNode extractContentJson(String rawResponse) {
        try {
            JsonNode envelope = objectMapper.readTree(rawResponse);
            JsonNode contentArray = envelope.path("content");
            if (!contentArray.isArray() || contentArray.isEmpty()) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Missing Anthropic content blocks");
            }
            for (JsonNode block : contentArray) {
                if ("text".equals(block.path("type").asString("")) && block.path("text").isString()) {
                    return LlmHttpTransport.parseJsonContent(objectMapper, block.path("text").asString());
                }
            }
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "Missing text content in Anthropic response");
        } catch (JacksonException ex) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "Anthropic returned malformed JSON", null, ex);
        }
    }
}
