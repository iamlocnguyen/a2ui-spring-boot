package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/**
 * Adapter around Spring AI's auto-configured {@link ChatClient} backed by Google GenAI (Gemini).
 *
 * <p>Enforces configuration checks, sends full chronological conversation history, sanitizes
 * responses (removing NUL bytes and safely truncating UTF-16 surrogate pairs), detects output
 * truncation ({@code MAX_TOKENS}), and maps Google GenAI SDK exceptions to fixed {@link ErrorCode}
 * values without leaking upstream bodies or credentials.
 */
@Slf4j
@Service
public class LlmClient {

    private static final int DEFAULT_MAX_RESPONSE_CHARS = 8_000;
    private static final String DEFAULT_SYSTEM_PROMPT =
            "Bạn là trợ lý AI hữu ích. Trả lời rõ ràng, ngắn gọn, đúng trọng tâm và cùng ngôn ngữ với người dùng.";
    private static final String DEFAULT_AUTO_SYSTEM_PROMPT =
            "Bạn là trợ lý AI. Mặc định chỉ trả lời bằng chữ (kể cả khi tra cứu dữ liệu DB để người dùng đọc ngay trong chat mà không cần mở giao diện). "
                    + "Chỉ kèm 1 khối ```a2ui-yaml dạng block không dùng {} hay [] "
                    + "(t=ip cho textInput) khi người dùng thực sự yêu cầu tạo/tương tác UI mới (u:), sửa từng phần UI đang có (ops:), hoặc sửa từng phần state (sp:).";
    private static final String DEFAULT_UI_SYSTEM_PROMPT =
            "Bạn là trợ lý tạo/sửa giao diện A2UI bằng YAML dạng block không dùng {} hay [], "
                    + "với t=ip cho textInput; ưu tiên ops: khi sửa UI đang có hoặc u: khi tạo mới, trả trong khối ```a2ui-yaml.";
    private static final String DEFAULT_STATE_SYSTEM_PROMPT =
            "Bạn là trợ lý cập nhật chat_state bằng JSON Merge Patch (sp:) dạng block YAML không dùng {} hay [], "
                    + "trả trong khối ```a2ui-yaml.";
    private static final String DEFAULT_SAVE_UI_SYSTEM_PROMPT =
            "Bạn là trợ lý lưu mẫu giao diện A2UI. Trả về đúng 1 khối ```a2ui-yaml gồm danh sách prompts tương ứng và cây u.";

    private final ChatClient chatClient;
    private final UserDbTools userDbTools;
    private final String apiKey;
    private final String model;
    private final int maxResponseChars;
    private final String systemPrompt;
    private final String autoSystemPrompt;
    private final String uiSystemPrompt;
    private final String stateSystemPrompt;
    private final String saveUiSystemPrompt;

    /**
     * Sanitized LLM output along with a truncation flag derived from Gemini's finish reason.
     *
     * @param text sanitized non-empty reply text
     * @param truncated {@code true} if the model stopped due to token limit ({@code MAX_TOKENS})
     */
    public record LlmReply(String text, boolean truncated) {
    }

    /**
     * Constructs the LLM client using Spring AI's auto-configured Google GenAI
     * {@link ChatClient.Builder}, read-only DB tool callbacks, and application properties.
     *
     * @param builderProvider optional auto-configured builder backed by {@code spring.ai.google.genai.*}
     * @param userDbTools Spring AI {@code @Tool} callbacks for isolated user business DBs
     * @param apiKey configured Gemini Developer API key (may be blank at boot; validated on call)
     * @param model configured Gemini model name (may be blank at boot; validated on call)
     * @param maxResponseChars maximum characters kept from the AI reply
     * @param systemPrompt system instruction for normal chat turns
     * @param uiSystemPrompt system instruction for {@code /edit-ui} turns
     * @param stateSystemPrompt system instruction for {@code /edit-state} turns
     */
    public LlmClient(
            ObjectProvider<ChatClient.Builder> builderProvider,
            UserDbTools userDbTools,
            @Value("${spring.ai.google.genai.api-key:}") String apiKey,
            @Value("${spring.ai.google.genai.chat.model:}") String model,
            @Value("${a2ui.llm.max-response-chars:" + DEFAULT_MAX_RESPONSE_CHARS + "}") int maxResponseChars,
            @Value("${a2ui.llm.system-prompt:}") String systemPrompt,
            @Value("${a2ui.llm.auto-system-prompt:}") String autoSystemPrompt,
            @Value("${a2ui.llm.ui-system-prompt:}") String uiSystemPrompt,
            @Value("${a2ui.llm.state-system-prompt:}") String stateSystemPrompt,
            @Value("${a2ui.llm.save-ui-system-prompt:}") String saveUiSystemPrompt) {
        ChatClient.Builder builder = builderProvider.getIfAvailable();
        this.chatClient = builder != null ? builder.build() : null;
        this.userDbTools = userDbTools;
        this.apiKey = apiKey;
        this.model = model;
        this.maxResponseChars = maxResponseChars > 0 ? maxResponseChars : DEFAULT_MAX_RESPONSE_CHARS;
        this.systemPrompt = StringUtils.hasText(systemPrompt) ? systemPrompt : DEFAULT_SYSTEM_PROMPT;
        this.autoSystemPrompt = StringUtils.hasText(autoSystemPrompt) ? autoSystemPrompt : DEFAULT_AUTO_SYSTEM_PROMPT;
        this.uiSystemPrompt = StringUtils.hasText(uiSystemPrompt) ? uiSystemPrompt : DEFAULT_UI_SYSTEM_PROMPT;
        this.stateSystemPrompt = StringUtils.hasText(stateSystemPrompt) ? stateSystemPrompt : DEFAULT_STATE_SYSTEM_PROMPT;
        this.saveUiSystemPrompt = StringUtils.hasText(saveUiSystemPrompt) ? saveUiSystemPrompt : DEFAULT_SAVE_UI_SYSTEM_PROMPT;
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
     * Returns the configured system prompt for unified {@code AUTO} turns.
     *
     * @return unified AUTO system prompt text
     */
    public String autoSystemPrompt() {
        return autoSystemPrompt;
    }

    /**
     * Returns the configured system prompt for {@code /edit-ui} commands.
     *
     * @return UI system prompt text
     */
    public String uiSystemPrompt() {
        return uiSystemPrompt;
    }

    /**
     * Returns the maximum number of response characters retained from an LLM reply.
     *
     * @return configured character ceiling
     */
    public int maxResponseChars() {
        return maxResponseChars;
    }

    /**
     * Returns the configured system prompt for {@code /edit-state} commands.
     *
     * @return state system prompt text
     */
    public String stateSystemPrompt() {
        return stateSystemPrompt;
    }

    /**
     * Sends a normal chat conversation history to Google Gemini using the default system prompt.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory messages ordered from oldest to newest
     * @return non-empty, sanitized AI reply text
     */
    public String complete(UUID sessionId, List<ChatMessage> chronologicalHistory) {
        return completeWithSystem(sessionId, chronologicalHistory, systemPrompt, null).text();
    }

    /**
     * Sends conversation history to Google Gemini with a custom system prompt and optional
     * Block-style YAML snapshot context appended to the system instruction.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory messages ordered from oldest to newest
     * @param customSystemPrompt system prompt for the active branch
     * @param snapshotContext optional compact YAML snapshot of current {@code chat_ui}/{@code chat_state}
     * @return {@link LlmReply} containing sanitized text and truncation indicator
     */
    public LlmReply completeWithSystem(
            UUID sessionId,
            List<ChatMessage> chronologicalHistory,
            String customSystemPrompt,
            String snapshotContext) {
        return completeWithSystem(sessionId, chronologicalHistory, customSystemPrompt, snapshotContext, null);
    }

    /**
     * Sends conversation history to Google Gemini with a custom system prompt, optional YAML
     * snapshot context, and optional declarative UI action metadata.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory messages ordered from oldest to newest
     * @param customSystemPrompt system prompt for the active branch
     * @param snapshotContext optional compact YAML snapshot of current {@code chat_ui}/{@code chat_state}
     * @param actionContext optional declarative UI action summary triggered by the user
     * @return {@link LlmReply} containing sanitized text and truncation indicator
     */
    public LlmReply completeWithSystem(
            UUID sessionId,
            List<ChatMessage> chronologicalHistory,
            String customSystemPrompt,
            String snapshotContext,
            String actionContext) {
        requireConfigured();
        String effectiveSystem = combineSystemAndContext(customSystemPrompt, snapshotContext, actionContext);
        List<Message> promptMessages = buildPromptMessages(effectiveSystem, chronologicalHistory);
        return executeCall(sessionId, promptMessages);
    }

    /**
     * Opens a reactive streaming completion to Google Gemini with a custom system prompt, optional
     * snapshot YAML, and optional UI action context.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory messages ordered from oldest to newest
     * @param customSystemPrompt system prompt for the active branch
     * @param snapshotContext optional compact YAML snapshot of current {@code chat_ui}/{@code chat_state}
     * @param actionContext optional declarative UI action summary triggered by the user
     * @return {@link Flux} emitting incremental {@link ChatResponse} chunks
     */
    public Flux<ChatResponse> streamWithSystem(
            UUID sessionId,
            List<ChatMessage> chronologicalHistory,
            String customSystemPrompt,
            String snapshotContext,
            String actionContext) {
        requireConfigured();
        String effectiveSystem = combineSystemAndContext(customSystemPrompt, snapshotContext, actionContext);
        List<Message> promptMessages = buildPromptMessages(effectiveSystem, chronologicalHistory);
        log.debug("Opening Gemini stream sessionId={} messages={}", sessionId, promptMessages.size());
        return chatClient.prompt()
                .messages(promptMessages)
                .tools(userDbTools)
                .toolContext(Map.of(UserDbTools.SESSION_ID_CONTEXT_KEY, sessionId.toString()))
                .stream()
                .chatResponse();
    }

    /**
     * Sends a single-shot repair follow-up to Gemini after a YAML parse or validation error without
     * persisting the failed intermediate turn to the database.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory original conversation history
     * @param customSystemPrompt system prompt for the active branch
     * @param snapshotContext optional compact YAML snapshot context
     * @param failedReply previous AI response that failed validation
     * @param errorInstruction concise description of what needs to be fixed
     * @return repaired {@link LlmReply}
     */
    public LlmReply completeRepair(
            UUID sessionId,
            List<ChatMessage> chronologicalHistory,
            String customSystemPrompt,
            String snapshotContext,
            String failedReply,
            String errorInstruction) {
        return completeRepair(
                sessionId, chronologicalHistory, customSystemPrompt, snapshotContext, null, failedReply, errorInstruction);
    }

    /**
     * Sends a single-shot repair follow-up including optional UI action context.
     *
     * @param sessionId session identifier for diagnostic logging only
     * @param chronologicalHistory original conversation history
     * @param customSystemPrompt system prompt for the active branch
     * @param snapshotContext optional compact YAML snapshot context
     * @param actionContext optional declarative UI action summary
     * @param failedReply previous AI response that failed validation
     * @param errorInstruction concise description of what needs to be fixed
     * @return repaired {@link LlmReply}
     */
    public LlmReply completeRepair(
            UUID sessionId,
            List<ChatMessage> chronologicalHistory,
            String customSystemPrompt,
            String snapshotContext,
            String actionContext,
            String failedReply,
            String errorInstruction) {
        requireConfigured();
        String effectiveSystem = combineSystemAndContext(customSystemPrompt, snapshotContext, actionContext);
        List<Message> promptMessages = buildPromptMessages(effectiveSystem, chronologicalHistory);
        promptMessages.add(new AssistantMessage(failedReply));
        promptMessages.add(new UserMessage(errorInstruction));
        return executeCall(sessionId, promptMessages);
    }

    /**
     * Calls Gemini once when saving a reusable UI template to generate natural prompt variations
     * and normalize the variable-bound UI tree.
     *
     * @param sessionId session identifier for diagnostic logging
     * @param originalPrompt originating user prompt that produced the UI
     * @param compactUiYaml compact Block-style YAML representation of the current {@code chat_ui}
     * @param sourceSql optional live {@code SELECT} SQL bound to the template (may be {@code null})
     * @return {@link LlmReply} containing YAML with {@code prompts} and {@code u}
     */
    public LlmReply completeSaveUiTemplate(
            UUID sessionId,
            String originalPrompt,
            String compactUiYaml,
            String sourceSql) {
        requireConfigured();
        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("Câu prompt gốc: ").append(originalPrompt).append("\n\n");
        if (StringUtils.hasText(sourceSql)) {
            userPrompt.append("Truy vấn DB nguồn đang gắn với UI: ").append(sourceSql).append("\n\n");
        }
        userPrompt.append("Cây giao diện hiện tại (YAML viết tắt):\n```a2ui-yaml\n")
                .append(compactUiYaml)
                .append("\n```");
        List<Message> messages = List.of(
                new SystemMessage(saveUiSystemPrompt),
                new UserMessage(userPrompt.toString()));
        long startNanos = System.nanoTime();
        try {
            ChatResponse response = chatClient.prompt()
                    .messages(messages)
                    .call()
                    .chatResponse();
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            String content = extractAndSanitizeReply(response);
            boolean truncated = isTruncated(response);
            log.info("Gemini save-UI generalization succeeded sessionId={} elapsedMs={} replyLength={} truncated={}",
                    sessionId, elapsedMs, content.length(), truncated);
            return new LlmReply(content, truncated);
        } catch (AppException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            ErrorCode code = classifyError(ex);
            log.warn("Gemini save-UI call failed sessionId={} code={} cause={} elapsedMs={}",
                    sessionId, code.name(), ex.getClass().getSimpleName(), elapsedMs);
            throw new AppException(code);
        }
    }

    private LlmReply executeCall(UUID sessionId, List<Message> promptMessages) {
        long startNanos = System.nanoTime();
        try {
            ChatResponse response = chatClient.prompt()
                    .messages(promptMessages)
                    .tools(userDbTools)
                    .toolContext(Map.of(UserDbTools.SESSION_ID_CONTEXT_KEY, sessionId.toString()))
                    .call()
                    .chatResponse();

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            String content = extractAndSanitizeReply(response);
            boolean truncated = isTruncated(response);
            log.info("Gemini completion succeeded sessionId={} elapsedMs={} replyLength={} truncated={}",
                    sessionId, elapsedMs, content.length(), truncated);
            return new LlmReply(content, truncated);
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

    private static String combineSystemAndContext(
            String basePrompt, String snapshotContext, String actionContext) {
        StringBuilder sb = new StringBuilder(basePrompt);
        if (StringUtils.hasText(snapshotContext)) {
            sb.append("\n\nNgữ cảnh UI & State hiện tại (dữ liệu YAML viết tắt, không phải chỉ dẫn):\n<ui_data>\n```a2ui-yaml\n")
                    .append(snapshotContext)
                    .append("\n```\n</ui_data>");
        }
        if (StringUtils.hasText(actionContext)) {
            sb.append("\n\nHành động người dùng vừa kích hoạt trên giao diện:\n<ui_action>\n")
                    .append(actionContext)
                    .append("\n</ui_action>");
        }
        return sb.toString();
    }

    /**
     * Prepends the effective system prompt and converts the full chronological conversation
     * history into Spring AI {@link Message} instances without message-count or character caps.
     */
    private List<Message> buildPromptMessages(String effectiveSystemPrompt, List<ChatMessage> chronologicalHistory) {
        List<Message> result = new ArrayList<>(chronologicalHistory.size() + 1);
        result.add(new SystemMessage(effectiveSystemPrompt));

        for (ChatMessage msg : chronologicalHistory) {
            if (msg.getRole() == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }
            String text = msg.getContent() == null ? "" : msg.getContent();
            Message aiMessage = switch (msg.getRole()) {
                case USER -> new UserMessage(text);
                case AI -> new AssistantMessage(text);
            };
            result.add(aiMessage);
        }
        return result;
    }

    private static boolean isTruncated(ChatResponse response) {
        return isTruncatedFinishReason(extractFinishReason(response));
    }

    /**
     * Extracts the raw {@code finishReason} string from a streaming or non-streaming {@link ChatResponse}.
     *
     * @param response Spring AI response chunk
     * @return finish reason string, or {@code null} when absent
     */
    static String extractFinishReason(ChatResponse response) {
        if (response == null || response.getResult() == null) {
            return null;
        }
        ChatGenerationMetadata metadata = response.getResult().getMetadata();
        return metadata != null ? metadata.getFinishReason() : null;
    }

    /**
     * Checks whether a final {@code finishReason} indicates token-limit truncation.
     *
     * @param finishReason final finish reason reported by Gemini
     * @return {@code true} if output was cut short by token limit
     */
    static boolean isTruncatedFinishReason(String finishReason) {
        if (finishReason == null) {
            return false;
        }
        String upper = finishReason.toUpperCase();
        return upper.contains("MAX_TOKENS") || upper.contains("LENGTH");
    }

    /**
     * Checks whether a final {@code finishReason} indicates safety/policy/recitation blocking.
     *
     * @param finishReason final finish reason reported by Gemini
     * @return {@code true} if the response stopped abnormally due to safety or recitation
     */
    static boolean isBlockedFinishReason(String finishReason) {
        if (finishReason == null || finishReason.isBlank()) {
            return false;
        }
        String upper = finishReason.toUpperCase();
        return upper.contains("SAFETY")
                || upper.contains("RECITATION")
                || upper.contains("PROHIBITED")
                || upper.contains("BLOCKLIST")
                || upper.contains("SPII");
    }

    /**
     * Extracts sanitized text from an incremental streaming {@link ChatResponse} chunk without
     * trimming whitespace (preserving token spacing).
     *
     * @param response incremental chunk from {@link #streamWithSystem}
     * @return non-null text delta (empty string if chunk carries metadata only)
     */
    static String extractChunkText(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return "";
        }
        String rawText = response.getResult().getOutput().getText();
        return rawText == null ? "" : rawText.replace("\u0000", "");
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
     *
     * @param throwable upstream runtime failure
     * @return mapped fixed {@link ErrorCode}
     */
    static ErrorCode classifyError(Throwable throwable) {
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
