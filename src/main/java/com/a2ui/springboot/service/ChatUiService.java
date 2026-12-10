package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.PatchStateRequest;
import com.a2ui.springboot.dto.PatchUiRequest;
import com.a2ui.springboot.dto.ReplaceStateRequest;
import com.a2ui.springboot.dto.ReplaceUiRequest;
import com.a2ui.springboot.dto.StateResponse;
import com.a2ui.springboot.dto.UiResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatState;
import com.a2ui.springboot.entity.ChatUi;
import com.a2ui.springboot.entity.MessageRole;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.exception.ResourceNotFoundException;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.ChatStateRepository;
import com.a2ui.springboot.repository.ChatUiRepository;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manages the lifecycle and independent updates of {@link ChatUi} ({@code chat_ui}) and
 * {@link ChatState} ({@code chat_state}) records attached 1-to-1 to AI chat messages.
 *
 * <p>Enforces session-to-message ownership (preventing IDOR), restricts UI attachment to AI
 * messages, enforces optimistic locking via {@code baseVersion} + JPA {@code @Version}, and
 * keeps {@code chat_ui} and {@code chat_state} versions strictly independent.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatUiService {

    private static final String EMPTY_STATE_JSON = "{}";

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatUiRepository chatUiRepository;
    private final ChatStateRepository chatStateRepository;
    private final UiValidator uiValidator;
    private final UiPatcher uiPatcher;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;

    /**
     * Reads the {@code chat_ui} record attached to a message within a session.
     *
     * @param sessionId owning session identifier
     * @param messageId target message identifier
     * @return current UI payload and version
     * @throws ResourceNotFoundException if the session, message, or UI record does not exist
     */
    @Transactional(readOnly = true)
    public UiResponse getUi(UUID sessionId, UUID messageId) {
        requireOwnedMessage(sessionId, messageId);
        ChatUi ui = chatUiRepository.findById(messageId)
                .orElseThrow(ResourceNotFoundException::chatUi);
        log.info("Fetched chat_ui sessionId={} messageId={} version={}",
                sessionId, messageId, ui.getVersion());
        return toUiResponse(ui, parseStoredJson(ui.getUiJson()));
    }

    /**
     * Creates or replaces the full {@code chat_ui} layout for an AI message.
     *
     * <p>On first creation, automatically initializes the paired 1-to-1 {@code chat_state} record
     * as {@code {}} in the same transaction so the pair is never half-initialized.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement request containing optional {@code baseVersion} and full UI JSON
     * @return persisted UI payload and updated version
     * @throws ResourceNotFoundException if the session or message does not exist in the session
     * @throws InvalidInputException if the message is not an AI message or the UI JSON is invalid
     * @throws AppException with {@link ErrorCode#VERSION_CONFLICT} on version mismatch
     */
    public UiResponse replaceUi(UUID sessionId, UUID messageId, ReplaceUiRequest request) {
        uiValidator.validateUi(request.ui());
        String serialized = serializeJson(request.ui());

        return executeInTxWithVersionGuard(() -> {
            requireOwnedAiMessage(sessionId, messageId);
            Instant now = Instant.now();
            ChatUi existing = chatUiRepository.findById(messageId).orElse(null);

            if (existing == null) {
                if (request.baseVersion() != null) {
                    throw new AppException(ErrorCode.VERSION_CONFLICT);
                }
                ChatUi createdUi = chatUiRepository.saveAndFlush(new ChatUi(messageId, serialized, now));
                // Pair 1-to-1 chat_state immediately so GET/PATCH /state works right away.
                chatStateRepository.saveAndFlush(new ChatState(messageId, EMPTY_STATE_JSON, now));
                log.info("Created chat_ui + empty chat_state sessionId={} messageId={} uiBytes={}",
                        sessionId, messageId, serialized.length());
                return toUiResponse(createdUi, request.ui());
            }

            if (request.baseVersion() == null) {
                throw new InvalidInputException("baseVersion là bắt buộc khi cập nhật giao diện đã tồn tại");
            }
            verifyVersion(request.baseVersion(), existing.getVersion());
            existing.replaceUi(serialized, now);
            ChatUi saved = chatUiRepository.saveAndFlush(existing);
            log.info("Replaced chat_ui sessionId={} messageId={} version={} uiBytes={}",
                    sessionId, messageId, saved.getVersion(), serialized.length());
            return toUiResponse(saved, request.ui());
        });
    }

    /**
     * Applies atomic targetId-based patch operations to an existing {@code chat_ui} record.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request patch request with {@code baseVersion} and {@code ops}
     * @return patched UI payload and incremented version
     * @throws ResourceNotFoundException if the session, message, or UI record does not exist
     * @throws InvalidInputException if any patch operation or the resulting UI tree is invalid
     * @throws AppException with {@link ErrorCode#VERSION_CONFLICT} on version mismatch
     */
    public UiResponse patchUi(UUID sessionId, UUID messageId, PatchUiRequest request) {
        return executeInTxWithVersionGuard(() -> {
            requireOwnedAiMessage(sessionId, messageId);
            ChatUi existing = chatUiRepository.findById(messageId)
                    .orElseThrow(ResourceNotFoundException::chatUi);
            verifyVersion(request.baseVersion(), existing.getVersion());

            JsonNode currentUi = parseStoredJson(existing.getUiJson());
            JsonNode patchedUi = uiPatcher.applyUiOps(currentUi, request.ops());
            String serialized = serializeJson(patchedUi);

            existing.replaceUi(serialized, Instant.now());
            ChatUi saved = chatUiRepository.saveAndFlush(existing);
            log.info("Patched chat_ui sessionId={} messageId={} ops={} version={}",
                    sessionId, messageId, request.ops().size(), saved.getVersion());
            return toUiResponse(saved, patchedUi);
        });
    }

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
     * Replaces the entire {@code chat_state} JSON object without touching {@code chat_ui}.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement request with {@code baseVersion} and full state JSON object
     * @return persisted state object and incremented state version
     * @throws ResourceNotFoundException if the session, message, or state record does not exist
     * @throws InvalidInputException if the state payload is not a valid JSON object
     * @throws AppException with {@link ErrorCode#VERSION_CONFLICT} on version mismatch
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
     * Applies an RFC 7386 JSON Merge Patch to {@code chat_state} without touching {@code chat_ui}.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request merge-patch request with {@code baseVersion} and partial JSON object
     * @return merged state object and incremented state version
     * @throws ResourceNotFoundException if the session, message, or state record does not exist
     * @throws InvalidInputException if the patch is not a valid JSON object or exceeds depth limits
     * @throws AppException with {@link ErrorCode#VERSION_CONFLICT} on version mismatch
     */
    public StateResponse patchState(UUID sessionId, UUID messageId, PatchStateRequest request) {
        return executeInTxWithVersionGuard(() -> {
            requireOwnedAiMessage(sessionId, messageId);
            ChatState existing = chatStateRepository.findById(messageId)
                    .orElseThrow(ResourceNotFoundException::chatState);
            verifyVersion(request.baseVersion(), existing.getVersion());

            JsonNode currentState = parseStoredJson(existing.getStateJson());
            JsonNode mergedState = uiPatcher.applyStateMergePatch(currentState, request.patch());
            String serialized = serializeJson(mergedState);

            existing.replaceState(serialized, Instant.now());
            ChatState saved = chatStateRepository.saveAndFlush(existing);
            log.info("Patched chat_state sessionId={} messageId={} version={} stateBytes={}",
                    sessionId, messageId, saved.getVersion(), serialized.length());
            return toStateResponse(saved, mergedState);
        });
    }

    /**
     * Wraps a transactional write so any JPA optimistic-locking race caught on flush/commit is
     * translated consistently into {@link ErrorCode#VERSION_CONFLICT}.
     */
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

    private static UiResponse toUiResponse(ChatUi ui, JsonNode parsedUi) {
        return new UiResponse(ui.getMessageId(), ui.getVersion(), parsedUi, ui.getUpdatedAt());
    }

    private static StateResponse toStateResponse(ChatState state, JsonNode parsedState) {
        return new StateResponse(state.getMessageId(), state.getVersion(), parsedState, state.getUpdatedAt());
    }
}
