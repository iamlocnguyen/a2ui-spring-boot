package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.MessageRole;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * Adapter around Spring AI's auto-configured {@link ChatClient} backed by Google GenAI (Gemini).
 *
 * <p>Enforces configuration checks, character-budgeted conversation history, response sanitization
 * (removing NUL bytes and safely truncating UTF-16 surrogate pairs), and maps Google GenAI SDK
 * exceptions to fixed {@link ErrorCode} values without leaking upstream bodies or credentials.
 */
@Slf4j
@Service
public class LlmClient {

    private static final int DEFAULT_HISTORY_LIMIT = 20;
    private static final int DEFAULT_MAX_CONTEXT_CHARS = 12_000;
    private static final int DEFAULT_MAX_RESPONSE_CHARS = 8_000;
    private static final String DEFAULT_SYSTEM_PROMPT =
            "Bạn là trợ lý AI hữu ích. Trả lời rõ ràng, ngắn gọn, đúng trọng tâm và cùng ngôn ngữ với người dùng.";

    private final ChatClient chatClient;
    private final String apiKey;
    private final String model;
    private final int historyLimit;
    private final int maxContextChars;
    private final int maxResponseChars;
    private final String systemPrompt;

    /**
     * Constructs the LLM client using Spring AI's auto-configured Google GenAI {@link ChatClient.Builder}
     * and application properties.
     *
     * @param builderProvider optional auto-configured builder backed by {@code spring.ai.google.genai.*}
     * @param apiKey configured Gemini Developer API key (may be blank at boot; validated on call)
     * @param model configured Gemini model name (may be blank at boot; validated on call)
     * @param historyLimit maximum number of recent DB messages loaded per turn
     * @param maxContextChars maximum total characters included in prompt context
     * @param maxResponseChars maximum characters kept from the AI reply
     * @param systemPrompt system instruction prepended to every completion request
     */
    public LlmClient(
            ObjectProvider<ChatClient.Builder> builderProvider,
            @Value("${spring.ai.google.genai.api-key:}") String apiKey,
            @Value("${spring.ai.google.genai.chat.model:}") String model,
            @Value("${a2ui.llm.history-limit:" + DEFAULT_HISTORY_LIMIT + "}") int historyLimit,
            @Value("${a2ui.llm.max-context-chars:" + DEFAULT_MAX_CONTEXT_CHARS + "}") int maxContextChars,
            @Value("${a2ui.llm.max-response-chars:" + DEFAULT_MAX_RESPONSE_CHARS + "}") int maxResponseChars,
            @Value("${a2ui.llm.system-prompt:}") String systemPrompt) {
        ChatClient.Builder builder = builderProvider.getIfAvailable();
        this.chatClient = builder != null ? builder.build() : null;
        this.apiKey = apiKey;
        this.model = model;
        this.historyLimit = historyLimit > 0 ? historyLimit : DEFAULT_HISTORY_LIMIT;
        this.maxContextChars = maxContextChars > 0 ? maxContextChars : DEFAULT_MAX_CONTEXT_CHARS;
        this.maxResponseChars = maxResponseChars > 0 ? maxResponseChars : DEFAULT_MAX_RESPONSE_CHARS;
        this.systemPrompt = StringUtils.hasText(systemPrompt) ? systemPrompt : DEFAULT_SYSTEM_PROMPT;
    }

    /**
     * Ensures that Gemini API key, model, and {@link ChatClient} are ready before sending a request.
     *
     * @throws AppException with {@link ErrorCode#LLM_NOT_CONFIGURED} if any required setting is blank
     */
    public void requireConfigured() {
        if (chatClient == null || !StringUtils.hasText(apiKey) || !StringUtils.hasText(model)) {
            log.warn("Gemini LLM is not configured (missing apiKey, model, or ChatClient)");
            throw new AppException(ErrorCode.LLM_NOT_CONFIGURED);
        }
    }

    /**
     * Returns the configured maximum number of recent messages to load as conversation history.
     *
     * @return positive history limit
     */
    public int historyLimit() {
        return historyLimit;
    }

    /**
     * Sends the chronological conversation history to Google Gemini and returns a sanitized reply.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory messages ordered from oldest to newest
     * @return non-empty, sanitized AI reply truncated to {@code maxResponseChars}
     * @throws AppException mapped to a fixed {@link ErrorCode} ({@code LLM_*}) on configuration,
     *     authentication, rate-limit, timeout, upstream, or malformed response errors
     */
    public String complete(UUID sessionId, List<ChatMessage> chronologicalHistory) {
        requireConfigured();

        List<Message> promptMessages = buildPromptMessages(chronologicalHistory);
        long startNanos = System.nanoTime();
        try {
            ChatResponse response = chatClient.prompt()
                    .messages(promptMessages)
                    .call()
                    .chatResponse();

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            String content = extractAndSanitizeReply(response);
            log.info("Gemini completion succeeded sessionId={} elapsedMs={} replyLength={}",
                    sessionId, elapsedMs, content.length());
            return content;
        } catch (AppException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            ErrorCode code = classifyError(ex);
            // Log only exception class and mapped code — never ex.getMessage(), which may contain upstream bodies/keys.
            log.warn("Gemini call failed sessionId={} code={} cause={} elapsedMs={}",
                    sessionId, code.name(), ex.getClass().getSimpleName(), elapsedMs);
            throw new AppException(code);
        }
    }

    /**
     * Selects the newest messages that fit within {@code maxContextChars} and prepends the system prompt.
     * Always keeps at least the latest message even if it alone exceeds the character budget.
     */
    private List<Message> buildPromptMessages(List<ChatMessage> chronologicalHistory) {
        List<Message> selectedReversed = new ArrayList<>();
        int usedChars = 0;

        for (int i = chronologicalHistory.size() - 1; i >= 0; i--) {
            ChatMessage msg = chronologicalHistory.get(i);
            String text = msg.getContent() == null ? "" : msg.getContent();
            if (!selectedReversed.isEmpty() && usedChars + text.length() > maxContextChars) {
                break;
            }
            if (msg.getRole() == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }
            Message aiMessage = switch (msg.getRole()) {
                case USER -> new UserMessage(text);
                case AI -> new AssistantMessage(text);
            };
            selectedReversed.add(aiMessage);
            usedChars += text.length();
        }
        Collections.reverse(selectedReversed);

        List<Message> result = new ArrayList<>(selectedReversed.size() + 1);
        result.add(new SystemMessage(systemPrompt));
        result.addAll(selectedReversed);
        return result;
    }

    /**
     * Extracts text from Spring AI's {@link ChatResponse}, strips NUL bytes, rejects empty replies,
     * and truncates safely at UTF-16 code-point boundaries.
     */
    private String extractAndSanitizeReply(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
        String rawText = response.getResult().getOutput().getText();
        if (rawText == null) {
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
        String sanitized = rawText.replace("\u0000", "").strip();
        if (sanitized.isEmpty()) {
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
        return truncateSafely(sanitized, maxResponseChars);
    }

    private static String truncateSafely(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        int end = maxChars;
        // Avoid splitting a UTF-16 surrogate pair (e.g., emoji) at the truncation boundary.
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * Walks the exception cause chain to map Google GenAI SDK errors ({@link ApiException},
     * {@link GenAiIOException}) and timeouts to fixed {@link ErrorCode} values.
     */
    private static ErrorCode classifyError(Throwable throwable) {
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            if (current instanceof ApiException apiEx) {
                return mapHttpStatus(apiEx.code());
            }
            if (current instanceof GenAiIOException) {
                return isTimeout(current) ? ErrorCode.LLM_TIMEOUT : ErrorCode.LLM_UPSTREAM_ERROR;
            }
        }
        return isTimeout(throwable) ? ErrorCode.LLM_TIMEOUT : ErrorCode.LLM_UPSTREAM_ERROR;
    }

    private static ErrorCode mapHttpStatus(int statusCode) {
        if (statusCode == 401 || statusCode == 403) {
            return ErrorCode.LLM_AUTH_FAILED;
        }
        if (statusCode == 429) {
            return ErrorCode.LLM_RATE_LIMITED;
        }
        if (statusCode == 408) {
            return ErrorCode.LLM_TIMEOUT;
        }
        return ErrorCode.LLM_UPSTREAM_ERROR;
    }

    private static boolean isTimeout(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof InterruptedIOException
                    || current instanceof SocketTimeoutException
                    || current instanceof HttpTimeoutException) {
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
}
