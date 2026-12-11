package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.ReplaceStateRequest;
import com.a2ui.springboot.dto.StateResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatState;
import com.a2ui.springboot.entity.MessageRole;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.exception.ResourceNotFoundException;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.ChatStateRepository;
import com.a2ui.springboot.service.A2uiYamlCodec.CodecException;
import com.a2ui.springboot.service.A2uiYamlCodec.SplitReply;
import com.a2ui.springboot.service.ChatUiService.UiSnapshot;
import com.a2ui.springboot.service.LlmClient.LlmReply;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Manages all {@code chat_state} operations: REST {@code GET/PUT /state} endpoints and the
 * {@code /edit-state} Gemini generation + Phase 3 persistence flow.
 *
 * <p>Intentionally has no class-level {@code @Transactional} so Phase 2 Gemini calls in
 * {@link #generateState} never hold a database connection.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatStateService {

    private static final String FALLBACK_MESSAGE =
            "Mình chưa cập nhật được trạng thái hợp lệ lần này. Bạn hãy thử lại lệnh /edit-state rõ hơn nhé.";

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatStateRepository chatStateRepository;
    private final LlmClient llmClient;
    private final A2uiYamlCodec yamlCodec;
    private final UiValidator uiValidator;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;

    /**
     * Reads the {@code chat_state} record paired with a message's UI.
     *
     * @param sessionId owning session identifier
     * @param messageId target message identifier
     * @return current state object and version
     * @throws ResourceNotFoundException if the session, message, or state record does not exist
     */
    @Transactional(readOnly = true)
    public StateResponse getState(UUID sessionId, UUID messageId) {
        requireOwnedMessage(sessionId, messageId);
        ChatState state = chatStateRepository.findById(messageId)
                .orElseThrow(ResourceNotFoundException::chatState);
        log.info("Fetched chat_state sessionId={} messageId={} version={}",
                sessionId, messageId, state.getVersion());
        return toStateResponse(state, parseStoredJson(state.getStateJson()));
    }

    /**
     * Replaces the entire {@code chat_state} JSON object via REST without touching {@code chat_ui}.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement request with {@code baseVersion} and full state JSON object
     * @return persisted state object and incremented state version
     */
    public StateResponse replaceState(UUID sessionId, UUID messageId, ReplaceStateRequest request) {
        uiValidator.validateStateObject(request.state());
        String serialized = serializeJson(request.state());

        return executeInTxWithVersionGuard(() -> {
            requireOwnedAiMessage(sessionId, messageId);
            ChatState existing = chatStateRepository.findById(messageId)
                    .orElseThrow(ResourceNotFoundException::chatState);
            verifyVersion(request.baseVersion(), existing.getVersion());

            existing.replaceState(serialized, Instant.now());
            ChatState saved = chatStateRepository.saveAndFlush(existing);
            log.info("Replaced chat_state sessionId={} messageId={} version={} stateBytes={}",
                    sessionId, messageId, saved.getVersion(), serialized.length());
            return toStateResponse(saved, request.state());
        });
    }

    /**
     * Phase 2 (outside transaction): calls Gemini for an {@code /edit-state} turn with up to 1
     * repair retry and validates the full replacement state object.
     *
     * @param sessionId session identifier for logging
     * @param chronologicalHistory ordered chat history including the {@code /edit-state} user turn
     * @param latestSnapshot existing UI/State snapshot in the session (must be non-null)
     * @return {@link StateTurnOutcome} carrying prose and optional validated {@link ObjectNode}
     */
    StateTurnOutcome generateState(UUID sessionId, List<ChatMessage> chronologicalHistory, UiSnapshot latestSnapshot) {
        String snapshotYaml = yamlCodec.encodeSnapshot(latestSnapshot.ui(), latestSnapshot.state());
        LlmReply reply = llmClient.completeWithSystem(
                sessionId, chronologicalHistory, llmClient.stateSystemPrompt(), snapshotYaml);

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SplitReply split = yamlCodec.splitReply(reply.text(), reply.truncated(), "Đã cập nhật trạng thái.");
                if (split.yamlContent() == null) {
                    throw new CodecException("Thiếu khối ```a2ui-yaml cho lệnh /edit-state");
                }
                ObjectNode fullState = yamlCodec.decodeFullState(split.yamlContent());
                uiValidator.validateStateObject(fullState);
                return new StateTurnOutcome(split.prose(), fullState);
            } catch (CodecException | InvalidInputException ex) {
                log.warn("Invalid /edit-state YAML on attempt={} sessionId={}: {}",
                        attempt + 1, sessionId, ex.getMessage());
                if (attempt == 1) {
                    break;
                }
                try {
                    reply = llmClient.completeRepair(
                            sessionId,
                            chronologicalHistory,
                            llmClient.stateSystemPrompt(),
                            snapshotYaml,
                            reply.text(),
                            "Khối a2ui-yaml trạng thái bị lỗi: " + ex.getMessage()
                                    + ". Hãy gửi lại đúng 1 khối ```a2ui-yaml dạng block không dùng {} hay [] đã sửa lỗi.");
                } catch (AppException llmErr) {
                    log.warn("Repair LLM call failed for /edit-state sessionId={} code={}",
                            sessionId, llmErr.getErrorCode());
                    break;
                }
            }
        }
        return new StateTurnOutcome(FALLBACK_MESSAGE, null);
    }

    /**
     * Phase 3 (must run inside an active transaction): checks that {@code chat_state.version} has
     * not changed since Phase 1 to prevent Lost Updates, then replaces {@code state_json}.
     *
     * @param baseSnapshot snapshot captured in Phase 1 (target UI message and expected version)
     * @param fullState validated full replacement state object from Phase 2
     * @return updated {@link StateResponse}
     */
    StateResponse persistGeneratedState(UiSnapshot baseSnapshot, ObjectNode fullState) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatStateService.persistGeneratedState must run inside Phase 3 transaction");

        UUID targetUiMsgId = baseSnapshot.messageId();
        ChatState latestState = chatStateRepository.findById(targetUiMsgId)
                .orElseThrow(ResourceNotFoundException::chatState);
        // Prevent Lost Update if REST PUT /state modified chat_state while Gemini was running in Phase 2.
        if (!Objects.equals(latestState.getVersion(), baseSnapshot.stateVersion())) {
            throw new AppException(ErrorCode.VERSION_CONFLICT);
        }

        latestState.replaceState(serializeJson(fullState), Instant.now());
        ChatState savedState = chatStateRepository.saveAndFlush(latestState);
        return toStateResponse(savedState, fullState);
    }

    private <T> T executeInTxWithVersionGuard(Supplier<T> action) {
        try {
            T result = transactionTemplate.execute(status -> action.get());
            if (result == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }
            return result;
        } catch (ObjectOptimisticLockingFailureException ex) {
            throw new AppException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private ChatMessage requireOwnedMessage(UUID sessionId, UUID messageId) {
        if (sessionId == null || !sessionRepository.existsById(sessionId)) {
            throw ResourceNotFoundException.chatSession();
        }
        if (messageId == null) {
            throw ResourceNotFoundException.chatMessage();
        }
        ChatMessage message = messageRepository.findById(messageId)
                .orElseThrow(ResourceNotFoundException::chatMessage);
        // Always check session ownership to block cross-session IDOR lookups.
        if (!sessionId.equals(message.getSessionId())) {
            throw ResourceNotFoundException.chatMessage();
        }
        return message;
    }

    private void requireOwnedAiMessage(UUID sessionId, UUID messageId) {
        ChatMessage message = requireOwnedMessage(sessionId, messageId);
        if (message.getRole() != MessageRole.AI) {
            throw new InvalidInputException("Chỉ tin nhắn của AI mới được gắn giao diện và trạng thái");
        }
    }

    private static void verifyVersion(Long expectedVersion, Long actualVersion) {
        if (expectedVersion == null || actualVersion == null || !expectedVersion.equals(actualVersion)) {
            throw new AppException(ErrorCode.VERSION_CONFLICT);
        }
    }

    private String serializeJson(JsonNode node) {
        try {
            return jsonMapper.writeValueAsString(node);
        } catch (JacksonException ex) {
            throw new InvalidInputException("Không thể tuần tự hoá dữ liệu JSON");
        }
    }

    private JsonNode parseStoredJson(String rawJson) {
        try {
            return jsonMapper.readTree(rawJson);
        } catch (JacksonException ex) {
            log.error("Corrupted JSON stored in database");
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private static StateResponse toStateResponse(ChatState state, JsonNode parsedState) {
        return new StateResponse(state.getMessageId(), state.getVersion(), parsedState, state.getUpdatedAt());
    }

    /**
     * Phase 2 result of an {@code /edit-state} turn ({@code fullState} is {@code null} on fallback).
     */
    record StateTurnOutcome(String prose, ObjectNode fullState) {
    }
}
