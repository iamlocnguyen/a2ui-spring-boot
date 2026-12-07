package com.a2ui.springboot.service;

import com.a2ui.springboot.config.LlmProperties;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Slf4j
@Service
@RequiredArgsConstructor
public class LlmClient {

    private final RestClient llmRestClient;
    private final LlmProperties properties;

    public void requireConfigured() {
        if (!properties.isConfigured()) {
            log.warn("LLM is not configured (missing baseUrl, apiKey, or model)");
            throw new AppException(ErrorCode.LLM_NOT_CONFIGURED);
        }
    }

    public int historyLimit() {
        return properties.historyLimit();
    }

    public String complete(UUID sessionId, List<ChatMessage> chronologicalHistory) {
        requireConfigured();

        List<OpenAiMessage> promptMessages = buildPromptMessages(chronologicalHistory);
        ChatCompletionsRequest payload = new ChatCompletionsRequest(
                properties.model().trim(),
                promptMessages,
                properties.maxTokens());

        long startNanos = System.nanoTime();
        try {
            ChatCompletionsResponse response = llmRestClient.post()
                    .uri(properties.chatCompletionsUrl())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + properties.apiKey().trim())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(ChatCompletionsResponse.class);

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            String content = extractAndSanitizeReply(response);
            log.debug("LLM completion succeeded for session {} in {} ms ({} chars)",
                    sessionId, elapsedMs, content.length());
            return content;
        } catch (AppException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            ErrorCode code = mapHttpStatus(ex.getStatusCode());
            log.warn("LLM HTTP error for session {} code={} upstreamStatus={} elapsedMs={}",
                    sessionId, code.name(), ex.getStatusCode().value(), elapsedMs);
            throw new AppException(code);
        } catch (ResourceAccessException ex) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            ErrorCode code = isTimeout(ex) ? ErrorCode.LLM_TIMEOUT : ErrorCode.LLM_UPSTREAM_ERROR;
            log.warn("LLM network error for session {} code={} cause={} elapsedMs={}",
                    sessionId, code.name(), ex.getMostSpecificCause().getClass().getSimpleName(), elapsedMs);
            throw new AppException(code);
        } catch (RestClientException ex) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.warn("LLM response parse error for session {} cause={} elapsedMs={}",
                    sessionId, ex.getMostSpecificCause().getClass().getSimpleName(), elapsedMs);
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        } catch (Exception ex) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.warn("Unexpected LLM error for session {} cause={} elapsedMs={}",
                    sessionId, ex.getClass().getSimpleName(), elapsedMs);
            throw new AppException(ErrorCode.LLM_UPSTREAM_ERROR);
        }
    }

    private List<OpenAiMessage> buildPromptMessages(List<ChatMessage> chronologicalHistory) {
        int budget = properties.maxContextChars();
        List<OpenAiMessage> selectedReversed = new ArrayList<>();
        int usedChars = 0;

        for (int i = chronologicalHistory.size() - 1; i >= 0; i--) {
            ChatMessage msg = chronologicalHistory.get(i);
            String text = msg.getContent() == null ? "" : msg.getContent();
            if (!selectedReversed.isEmpty() && usedChars + text.length() > budget) {
                break;
            }
            selectedReversed.add(new OpenAiMessage(msg.getRole().toOpenAiRole(), text));
            usedChars += text.length();
        }
        Collections.reverse(selectedReversed);

        List<OpenAiMessage> result = new ArrayList<>(selectedReversed.size() + 1);
        result.add(new OpenAiMessage("system", properties.systemPrompt()));
        result.addAll(selectedReversed);
        return result;
    }

    private String extractAndSanitizeReply(ChatCompletionsResponse response) {
        if (response == null || response.choices() == null || response.choices().isEmpty()) {
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
        Choice first = response.choices().getFirst();
        if (first == null || first.message() == null || first.message().content() == null) {
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
        String sanitized = first.message().content().replace("\u0000", "").strip();
        if (sanitized.isEmpty()) {
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
        return truncateSafely(sanitized, properties.maxResponseChars());
    }

    private static String truncateSafely(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static ErrorCode mapHttpStatus(HttpStatusCode statusCode) {
        int code = statusCode.value();
        if (code == 401 || code == 403) {
            return ErrorCode.LLM_AUTH_FAILED;
        }
        if (code == 429) {
            return ErrorCode.LLM_RATE_LIMITED;
        }
        return ErrorCode.LLM_UPSTREAM_ERROR;
    }

    private static boolean isTimeout(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof HttpTimeoutException || current instanceof SocketTimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase().contains("timed out")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ChatCompletionsRequest(
            String model,
            List<OpenAiMessage> messages,
            @JsonProperty("max_tokens") Integer maxTokens) {
    }

    private record OpenAiMessage(String role, String content) {
    }

    private record ChatCompletionsResponse(List<Choice> choices) {
    }

    private record Choice(ChoiceMessage message) {
    }

    private record ChoiceMessage(String role, String content) {
    }
}
