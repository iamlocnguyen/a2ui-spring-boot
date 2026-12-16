package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.ReplaceStateRequest;
import com.a2ui.springboot.dto.StatePatchPayload;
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
import com.a2ui.springboot.service.ChatUiService.UiSnapshot;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
 * Manages all {@code chat_state} operations: REST {@code GET/PUT /state} endpoints, state object
 * validation, Phase 1 action-state persistence, and Phase 3 persistence.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatStateService {

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatStateRepository chatStateRepository;
    private final UiValidator uiValidator;
    private final UiPatcher uiPatcher;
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
        log.info("Fetched chat_state sessionId={} messageId={}", sessionId, messageId);
        return toStateResponse(state, parseStoredJson(state.getStateJson()));
    }

    /**
     * Replaces the entire {@code chat_state} JSON object via REST using Last-Write-Wins semantics
     * without modifying {@code chat_ui}.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement request with full state JSON object
     * @return persisted state object
     */
    public StateResponse replaceState(UUID sessionId, UUID messageId, ReplaceStateRequest request) {
        uiValidator.validateStateObject(request.state());
        String serialized = serializeJson(request.state());

        StateResponse result = transactionTemplate.execute(status -> {
            requireOwnedAiMessage(sessionId, messageId);
            ChatState existing = chatStateRepository.findById(messageId)
                    .orElseThrow(ResourceNotFoundException::chatState);

            existing.replaceState(serialized, Instant.now());
            ChatState saved = chatStateRepository.saveAndFlush(existing);
            log.info("Replaced chat_state sessionId={} messageId={} stateBytes={}",
                    sessionId, messageId, serialized.length());
            return toStateResponse(saved, request.state());
        });
        if (result == null) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
        return result;
    }

    /**
     * Validates that a decoded full state payload is a NUL-free JSON object.
     *
     * @param fullState decoded JSON state object
     */
    void validateState(ObjectNode fullState) {
        uiValidator.validateStateObject(fullState);
    }

    /**
     * Dry-run validates an RFC 7386 JSON Merge Patch against the current snapshot state.
     *
     * @param baseSnapshot snapshot captured in Phase 1 (must be non-null)
     * @param statePatch decoded JSON Merge Patch object
     * @return resulting merged state object
     */
    ObjectNode validatePatch(UiSnapshot baseSnapshot, ObjectNode statePatch) {
        if (baseSnapshot == null) {
            throw new InvalidInputException(
                    "Phiên chat chưa có giao diện nào nên không thể chỉ trả về state; hãy tạo u: trước hoặc chỉ trả lời bằng chữ");
        }
        return uiPatcher.applyStateMergePatch(baseSnapshot.state(), statePatch);
    }

    /**
     * Phase 3 (must run inside an active transaction): merges an RFC 7386 JSON Merge Patch onto the
     * latest persisted {@code state_json} for the active UI message and returns the minimal patch
     * payload for client merging.
     *
     * @param baseSnapshot snapshot captured in Phase 1 (target UI message)
     * @param statePatch validated JSON Merge Patch object from Phase 2
     * @return {@link StatePatchPayload} carrying {@code messageId} and the merge patch
     */
    StatePatchPayload persistPatchedState(UiSnapshot baseSnapshot, ObjectNode statePatch) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatStateService.persistPatchedState must run inside Phase 3 transaction");

        UUID targetUiMsgId = baseSnapshot.messageId();
        ChatState latestState = chatStateRepository.findById(targetUiMsgId)
                .orElseThrow(ResourceNotFoundException::chatState);
        JsonNode currentState = parseStoredJson(latestState.getStateJson());
        ObjectNode nextState = uiPatcher.applyStateMergePatch(currentState, statePatch);

        latestState.replaceState(serializeJson(nextState), Instant.now());
        chatStateRepository.saveAndFlush(latestState);
        return new StatePatchPayload(targetUiMsgId, statePatch);
    }

    /**
     * Persists updated client state carried inside a {@code UiActionRequest} during Phase 1 so the
     * subsequent LLM call sees the exact state the user submitted.
     *
     * @param messageId active UI message identifier
     * @param newState validated JSON object from the client
     */
    void overwriteStateInTx(UUID messageId, JsonNode newState) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatStateService.overwriteStateInTx must run inside Phase 1 transaction");
        uiValidator.validateStateObject(newState);
        ChatState existing = chatStateRepository.findById(messageId)
                .orElseThrow(ResourceNotFoundException::chatState);
        existing.replaceState(serializeJson(newState), Instant.now());
        chatStateRepository.saveAndFlush(existing);
    }

    /**
     * Phase 3 (must run inside an active transaction): replaces {@code state_json} for the active
     * UI message using Last-Write-Wins semantics.
     *
     * @param baseSnapshot snapshot captured in Phase 1 (target UI message)
     * @param fullState validated full replacement state object from Phase 2
     * @return updated {@link StateResponse}
     */
    StateResponse persistGeneratedState(UiSnapshot baseSnapshot, ObjectNode fullState) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatStateService.persistGeneratedState must run inside Phase 3 transaction");

        UUID targetUiMsgId = baseSnapshot.messageId();
        ChatState latestState = chatStateRepository.findById(targetUiMsgId)
                .orElseThrow(ResourceNotFoundException::chatState);

        latestState.replaceState(serializeJson(fullState), Instant.now());
        ChatState savedState = chatStateRepository.saveAndFlush(latestState);
        return toStateResponse(savedState, fullState);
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
        return new StateResponse(state.getMessageId(), parsedState, state.getUpdatedAt());
    }
}
