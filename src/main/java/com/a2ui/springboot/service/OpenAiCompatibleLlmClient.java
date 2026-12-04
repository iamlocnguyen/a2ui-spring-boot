package com.a2ui.springboot.service;

import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * OpenAI-compatible Chat Completions client using JDK HttpClient so service stays decoupled from spring-web.
 */
public class OpenAiCompatibleLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleLlmClient.class);
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;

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
        if (!isConfigured()) {
            throw new LlmException(ErrorCode.NOT_CONFIGURED, "LLM service is not configured");
        }

        String endpoint = buildEndpoint(config.baseUrl());
        String requestBody = buildRequestBody(systemPrompt, userPrompt);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(config.timeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + config.apiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                .build();

        CompletableFuture<HttpResponse<InputStream>> future = httpClient.sendAsync(
                request,
                HttpResponse.BodyHandlers.ofInputStream()
        );

        try {
            HttpResponse<InputStream> response = future
                    .orTimeout(config.timeoutSeconds(), TimeUnit.SECONDS)
                    .get();

            int status = response.statusCode();
            if (status == 429) {
                Integer retryAfter = parseRetryAfter(response);
                drainQuietly(response.body());
                throw new LlmException(ErrorCode.RATE_LIMITED, "LLM rate limited", retryAfter, null);
            }
            if (status == 401 || status == 403) {
                drainQuietly(response.body());
                log.error("LLM upstream authentication error status={}", status);
                throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable");
            }
            if (status < 200 || status >= 300) {
                drainQuietly(response.body());
                log.warn("LLM upstream error status={}", status);
                throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable");
            }

            String rawBody = readBounded(response.body());
            return extractContentJson(rawBody);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof TimeoutException) {
                future.cancel(true);
                throw new LlmException(ErrorCode.TIMEOUT, "LLM request timed out", null, cause);
            }
            if (cause instanceof LlmException llmEx) {
                throw llmEx;
            }
            log.warn("LLM transport error: {}", cause != null ? cause.getClass().getSimpleName() : "unknown");
            throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable", null, cause);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new LlmException(ErrorCode.UNAVAILABLE, "LLM request interrupted", null, ex);
        } catch (IOException ex) {
            log.warn("LLM response read error: {}", ex.getClass().getSimpleName());
            throw new LlmException(ErrorCode.UNAVAILABLE, "LLM service unavailable", null, ex);
        }
    }

    private String buildEndpoint(String baseUrl) {
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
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
        ObjectNode responseFormat = objectMapper.createObjectNode();
        responseFormat.put("type", "json_object");
        root.set("response_format", responseFormat);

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
            String content = stripSingleMarkdownFence(contentNode.asString().trim());
            return objectMapper.readTree(content);
        } catch (JacksonException ex) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM returned malformed JSON", null, ex);
        }
    }

    static String stripSingleMarkdownFence(String text) {
        if (text.startsWith("```")) {
            int firstNewline = text.indexOf('\n');
            int lastFence = text.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                return text.substring(firstNewline + 1, lastFence).trim();
            }
        }
        return text;
    }

    private static String readBounded(InputStream is) throws IOException {
        try (is) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = is.read(buf)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM response exceeded byte limit");
                }
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static void drainQuietly(InputStream is) {
        if (is != null) {
            try {
                is.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static Integer parseRetryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After")
                .flatMap(val -> {
                    try {
                        int seconds = Integer.parseInt(val.trim());
                        return java.util.Optional.of(Math.min(Math.max(seconds, 1), 120));
                    } catch (NumberFormatException ex) {
                        return java.util.Optional.empty();
                    }
                })
                .orElse(null);
    }
}
