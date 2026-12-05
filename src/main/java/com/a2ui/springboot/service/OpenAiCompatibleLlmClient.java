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
 * OpenAI-compatible Chat Completions client (supports OpenAI, Gemini, DeepSeek, Groq, OpenRouter, Ollama, vLLM).
 */
public class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);

    private final LlmClientConfig config;
    private final ObjectMapper objectMapper;
    private final A2uiPromptBuilder promptBuilder;
    private final HttpClient httpClient;

    public OpenAiCompatibleLlmClient(LlmClientConfig config, ObjectMapper objectMapper) {
        this(config, objectMapper, new A2uiPromptBuilder(new A2uiCatalog(List.of())));
    }

    public OpenAiCompatibleLlmClient(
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
        return config != null && config.isConfigured();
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
                config.isConfigured(),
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
        if (repairFeedback != null && !repairFeedback.isBlank() && mode == PromptMode.MINIMAL) {
            log.info("A2UI repair retry triggered under promptMode=MINIMAL");
        }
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
            throw new LlmException(ErrorCode.NOT_CONFIGURED, "LLM service is not configured");
        }
        Duration effectiveTimeout = clampTimeout(timeout, config.timeoutSeconds());
        String endpoint = buildEndpoint(config.baseUrl());
        String requestBody = buildRequestBody(systemPrompt, userPrompt);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(effectiveTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json");
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            reqBuilder.header("Authorization", "Bearer " + config.apiKey().trim());
        }
        HttpRequest request = reqBuilder
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        String rawBody = LlmHttpTransport.sendAndReadBody(httpClient, request, effectiveTimeout, log);
        return extractContentJson(rawBody);
    }

    private static Duration clampTimeout(Duration requested, int maxSeconds) {
        Duration configDuration = Duration.ofSeconds(Math.max(1, maxSeconds));
        if (requested == null || requested.isNegative() || requested.isZero()) {
            return configDuration;
        }
        return requested.compareTo(configDuration) < 0 ? requested : configDuration;
    }

    private String buildEndpoint(String baseUrl) {
        String trimmed = LlmHttpTransport.trimTrailingSlashes(baseUrl);
        if (trimmed.endsWith("/chat/completions")) {
            return trimmed;
        }
        return trimmed + "/chat/completions";
    }

    private String buildRequestBody(String systemPrompt, String userPrompt) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", config.model().trim());
        root.put("temperature", 0.2);
        root.put("max_tokens", config.maxTokens());
        if (config.supportsJsonMode()) {
            ObjectNode responseFormat = objectMapper.createObjectNode();
            responseFormat.put("type", "json_object");
            root.set("response_format", responseFormat);
        }

        ArrayNode messages = objectMapper.createArrayNode();
        ObjectNode sys = objectMapper.createObjectNode();
        sys.put("role", "system");
        sys.put("content", systemPrompt);
        messages.add(sys);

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
            JsonNode contentNode = envelope.path("choices").path(0).path("message").path("content");
            if (!contentNode.isString()) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Missing choices[0].message.content");
            }
            return LlmHttpTransport.parseJsonContent(objectMapper, contentNode.asString());
        } catch (JacksonException ex) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM returned malformed JSON", null, ex);
        }
    }

    static String stripSingleMarkdownFence(String text) {
        return LlmHttpTransport.stripSingleMarkdownFence(text);
    }
}
