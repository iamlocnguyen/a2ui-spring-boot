package com.a2ui.springboot.service;

import com.a2ui.springboot.controller.A2uiCatalogController;
import com.a2ui.springboot.dto.SendMessageRequest;
import com.a2ui.springboot.dto.SendMessageResponse;
import com.a2ui.springboot.exception.ApiErrorResponse;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.service.A2uiYamlCodec.CodecException;
import com.a2ui.springboot.service.A2uiYamlCodec.SplitReply;
import com.a2ui.springboot.service.ChatService.ChatRoute;
import com.a2ui.springboot.service.ChatService.Phase2Result;
import com.a2ui.springboot.service.ChatService.PreparedTurn;
import com.a2ui.springboot.service.LlmClient.LlmReply;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

/**
 * Orchestrates Server-Sent Events (SSE) streaming turns for
 * {@code POST /api/chat-sessions/{sessionId}/messages/stream} while preserving the 3-phase
 * non-blocking database transaction contract.
 *
 * <p>Phase 1 validation and user-message persistence execute synchronously before the
 * {@link SseEmitter} is returned so {@code 400}/{@code 404}/{@code 409} errors return standard
 * {@link ApiErrorResponse} JSON. Phase 2 streaming and Phase 3 commits run on a virtual thread,
 * releasing the per-session concurrency lock strictly in the worker's {@code finally} block.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatStreamService {

    private static final long SSE_TIMEOUT_MS = 180_000L;
    private static final String BLOCKED_FALLBACK =
            "Phản hồi bị bộ lọc an toàn của AI chặn. Bạn hãy thử diễn đạt lại yêu cầu nhé.";

    private final ChatService chatService;
    private final LlmClient llmClient;
    private final A2uiYamlCodec yamlCodec;
    private final UserDbService userDbService;

    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Shuts down the virtual-thread executor cleanly when the Spring context closes.
     */
    @PreDestroy
    void shutdownExecutor() {
        virtualExecutor.close();
    }

    /**
     * Validates preconditions synchronously in Phase 1 and starts an asynchronous SSE stream for
     * Phase 2 (Gemini streaming + YAML validation/repair) and Phase 3 (atomic persistence).
     *
     * @param sessionId owning session identifier
     * @param request user message or UI action request
     * @param requestPath request URI path used if an async {@code error} event is emitted
     * @return live {@link SseEmitter} streaming JSON events
     */
    public SseEmitter streamMessage(UUID sessionId, SendMessageRequest request, String requestPath) {
        if (sessionId == null) {
            throw com.a2ui.springboot.exception.ResourceNotFoundException.chatSession();
        }
        llmClient.requireConfigured();

        Object lockToken = chatService.acquireSessionLock(sessionId);
        boolean handedOff = false;
        try {
            PreparedTurn turn = chatService.preparePhase1(sessionId, request);
            SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
            SafeSseSink sink = new SafeSseSink(emitter);

            // Never release activeSessions inside emitter callbacks; only the worker finally block owns it.
            emitter.onTimeout(sink::markGone);
            emitter.onError(ex -> sink.markGone());
            emitter.onCompletion(sink::markGone);

            virtualExecutor.execute(() -> runWorker(turn, lockToken, sink, requestPath));
            handedOff = true;
            return emitter;
        } finally {
            if (!handedOff) {
                chatService.releaseSessionLock(sessionId, lockToken);
            }
        }
    }

    private void runWorker(PreparedTurn turn, Object lockToken, SafeSseSink sink, String requestPath) {
        long startNanos = System.nanoTime();
        try {
            log.info("Starting SSE stream sessionId={} route={} userMsgId={}",
                    turn.sessionId(), turn.route(), turn.userMessage().getId());
            sink.send("userMessage", ChatService.toMessageResponse(turn.userMessage(), false));

            Phase2Result phase2 = executeStreamPhase2(turn, sink);
            SendMessageResponse response = chatService.commitPhase3(turn, phase2);

            emitPersistedUiEvents(sink, response);
            sink.send("done", response);

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("Completed SSE stream sessionId={} route={} aiMsgId={} hasUi={} elapsedMs={}",
                    turn.sessionId(), turn.route(), response.aiMessage().id(),
                    response.aiMessage().hasUi(), elapsedMs);
        } catch (AppException ex) {
            log.warn("SSE stream failed sessionId={} code={}", turn.sessionId(), ex.getErrorCode());
            sink.send("error", ApiErrorResponse.of(ex.getErrorCode(), ex.getMessage(), requestPath, null));
        } catch (RuntimeException ex) {
            log.error("Unexpected SSE stream failure sessionId={} cause={}",
                    turn.sessionId(), ex.getClass().getSimpleName(), ex);
            sink.send("error", ApiErrorResponse.of(ErrorCode.INTERNAL_ERROR, null, requestPath, null));
        } finally {
            userDbService.clearSessionQuery(turn.sessionId());
            chatService.releaseSessionLock(turn.sessionId(), lockToken);
            sink.complete();
        }
    }

    private Phase2Result executeStreamPhase2(PreparedTurn turn, SafeSseSink sink) {
        if (turn.declaredDbAction() != null) {
            Phase2Result directResult = chatService.executeDeclaredDbAction(turn);
            if (!directResult.prose().isBlank()) {
                sink.send("delta", Map.of("text", directResult.prose()));
            }
            return directResult;
        }
        Optional<Phase2Result> replayed = chatService.tryReplaySavedTemplate(turn);
        if (replayed.isPresent()) {
            Phase2Result replayResult = replayed.get();
            if (!replayResult.prose().isBlank()) {
                sink.send("delta", Map.of("text", replayResult.prose()));
            }
            return replayResult;
        }

        StreamAccumulation acc = consumeStreamWithTransientRetry(turn, sink);

        if (LlmClient.isBlockedFinishReason(acc.lastFinishReason())) {
            String safeProse = acc.streamedProse().isBlank()
                    ? BLOCKED_FALLBACK
                    : acc.streamedProse().strip();
            if (acc.streamedProse().isBlank()) {
                sink.send("delta", Map.of("text", safeProse));
            }
            return Phase2Result.textOnly(safeProse);
        }

        boolean truncated = LlmClient.isTruncatedFinishReason(acc.lastFinishReason());
        try {
            SplitReply split = yamlCodec.finalizeSplit(
                    acc.streamedProse(),
                    acc.splitter(),
                    truncated,
                    chatService.defaultProseFor(turn.route()));
            return chatService.evaluateSplitReply(turn.route(), split, turn.latestSnapshot());
        } catch (CodecException | InvalidInputException ex) {
            log.warn("Invalid streamed YAML route={} sessionId={}: {}",
                    turn.route(), turn.sessionId(), ex.getMessage());
            return repairAfterStream(turn, sink, acc, ex);
        }
    }

    private StreamAccumulation consumeStreamWithTransientRetry(PreparedTurn turn, SafeSseSink sink) {
        String systemPrompt = chatService.systemPromptFor(turn.route());
        int maxChars = llmClient.maxResponseChars();

        for (int attempt = 0; attempt < 2; attempt++) {
            StringBuilder rawReply = new StringBuilder();
            StringBuilder streamedProse = new StringBuilder();
            AtomicBoolean anyEventSent = new AtomicBoolean(false);
            AtomicBoolean buildingNotified = new AtomicBoolean(false);

            FenceSplitter splitter = new FenceSplitter(
                    proseChunk -> {
                        streamedProse.append(proseChunk);
                        if (!proseChunk.isEmpty()) {
                            anyEventSent.set(true);
                            sink.send("delta", Map.of("text", proseChunk));
                        }
                    },
                    () -> {
                        if (buildingNotified.compareAndSet(false, true)) {
                            anyEventSent.set(true);
                            sink.send("status", Map.of("phase", "building_ui"));
                        }
                    });

            String lastFinishReason = null;
            int charCount = 0;
            try {
                Flux<ChatResponse> flux = llmClient.streamWithSystem(
                        turn.sessionId(),
                        turn.chronologicalHistory(),
                        systemPrompt,
                        turn.snapshotYaml(),
                        turn.actionContext());

                for (ChatResponse chunk : flux.toIterable()) {
                    String reason = LlmClient.extractFinishReason(chunk);
                    if (reason != null && !reason.isBlank()) {
                        lastFinishReason = reason;
                    }
                    String textChunk = LlmClient.extractChunkText(chunk);
                    if (textChunk.isEmpty()) {
                        continue;
                    }
                    int remaining = maxChars - charCount;
                    if (remaining <= 0) {
                        break;
                    }
                    String bounded = clampChunk(textChunk, remaining);
                    charCount += bounded.length();
                    rawReply.append(bounded);
                    splitter.accept(bounded);
                }
                splitter.finish();

                if (rawReply.toString().isBlank()) {
                    throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
                }
                return new StreamAccumulation(
                        rawReply.toString(), streamedProse.toString(), splitter, lastFinishReason);
            } catch (AppException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                ErrorCode code = LlmClient.classifyError(ex);
                boolean transientBeforeDelta = !anyEventSent.get()
                        && (code == ErrorCode.LLM_TIMEOUT || code == ErrorCode.LLM_UPSTREAM_ERROR);
                log.warn("Gemini stream error sessionId={} attempt={} code={} cause={}",
                        turn.sessionId(), attempt + 1, code.name(), ex.getClass().getSimpleName());
                if (transientBeforeDelta && attempt == 0) {
                    continue;
                }
                throw new AppException(code);
            }
        }
        throw new AppException(ErrorCode.LLM_UPSTREAM_ERROR);
    }

    private Phase2Result repairAfterStream(
            PreparedTurn turn,
            SafeSseSink sink,
            StreamAccumulation acc,
            RuntimeException validationErr) {
        sink.send("status", Map.of("phase", "repairing_ui"));
        String systemPrompt = chatService.systemPromptFor(turn.route());
        boolean hasStreamedProse = !acc.streamedProse().isBlank();

        try {
            LlmReply repaired = llmClient.completeRepair(
                    turn.sessionId(),
                    turn.chronologicalHistory(),
                    systemPrompt,
                    turn.snapshotYaml(),
                    turn.actionContext(),
                    acc.rawReply(),
                    "Khối a2ui-yaml bị lỗi: " + validationErr.getMessage()
                            + ". Hãy gửi lại đúng 1 khối ```a2ui-yaml dạng block không dùng {} hay [] đã sửa lỗi.");

            SplitReply repairSplit = yamlCodec.splitReply(
                    repaired.text(), repaired.truncated(), chatService.defaultProseFor(turn.route()));
            // Preserve prose already streamed to the UI so the chat bubble never jumps on repair.
            String finalProse = hasStreamedProse ? acc.streamedProse().strip() : repairSplit.prose();
            if (!hasStreamedProse && !finalProse.isEmpty()) {
                sink.send("delta", Map.of("text", finalProse));
            }
            return chatService.evaluateSplitReply(
                    turn.route(),
                    new SplitReply(finalProse, repairSplit.yamlContent()),
                    turn.latestSnapshot());
        } catch (CodecException | AppException ex) {
            log.warn("Stream YAML repair failed route={} sessionId={}: {}",
                    turn.route(), turn.sessionId(), ex.getMessage());
        }

        if (turn.route() == ChatRoute.AUTO && hasStreamedProse) {
            sink.send("status", Map.of(
                    "phase", "ui_skipped",
                    "message", "Không dựng được giao diện hợp lệ lần này."));
            return Phase2Result.textOnly(acc.streamedProse().strip());
        }

        String fallback = chatService.fallbackMessageFor(turn.route());
        if (!hasStreamedProse) {
            sink.send("delta", Map.of("text", fallback));
            return Phase2Result.textOnly(fallback);
        }
        return Phase2Result.textOnly(acc.streamedProse().strip());
    }

    private static void emitPersistedUiEvents(SafeSseSink sink, SendMessageResponse response) {
        if (response.ui() != null) {
            UUID surfaceId = response.ui().messageId();
            sink.send("createSurface", Map.of(
                    "surfaceId", surfaceId,
                    "catalogId", A2uiCatalogController.CATALOG_ID));
            sink.send("updateComponents", Map.of(
                    "surfaceId", surfaceId,
                    "ui", response.ui()));
            if (response.state() != null) {
                sink.send("updateDataModel", Map.of(
                        "surfaceId", surfaceId,
                        "state", response.state()));
            }
            return;
        }
        if (response.uiPatch() != null) {
            UUID surfaceId = response.uiPatch().messageId();
            sink.send("patchComponents", Map.of(
                    "surfaceId", surfaceId,
                    "patch", response.uiPatch()));
            if (response.statePatch() != null) {
                sink.send("patchDataModel", Map.of(
                        "surfaceId", response.statePatch().messageId(),
                        "patch", response.statePatch()));
            }
            return;
        }
        if (response.state() != null) {
            sink.send("updateDataModel", Map.of(
                    "surfaceId", response.state().messageId(),
                    "state", response.state()));
            return;
        }
        if (response.statePatch() != null) {
            sink.send("patchDataModel", Map.of(
                    "surfaceId", response.statePatch().messageId(),
                    "patch", response.statePatch()));
        }
    }

    private static String clampChunk(String text, int remaining) {
        if (text.length() <= remaining) {
            return text;
        }
        int end = remaining;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private record StreamAccumulation(
            String rawReply,
            String streamedProse,
            FenceSplitter splitter,
            String lastFinishReason) {
    }

    /**
     * Thread-safe SSE emitter guard that ignores writes after client disconnect/timeout so the
     * background worker still completes persistence and releases {@code activeSessions}.
     */
    private static final class SafeSseSink {

        private final SseEmitter emitter;
        private volatile boolean clientGone;

        private SafeSseSink(SseEmitter emitter) {
            this.emitter = emitter;
        }

        synchronized void send(String eventName, Object data) {
            if (clientGone) {
                return;
            }
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .data(data, MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException ex) {
                clientGone = true;
            }
        }

        void markGone() {
            clientGone = true;
        }

        synchronized void complete() {
            if (clientGone) {
                return;
            }
            clientGone = true;
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {
                // Emitter already completed or timed out.
            }
        }
    }
}
