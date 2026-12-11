package com.a2ui.springboot.service;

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
import com.a2ui.springboot.service.A2uiYamlCodec.CodecException;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedUiBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.SplitReply;
import com.a2ui.springboot.service.LlmClient.LlmReply;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manages all {@code chat_ui} operations: REST {@code GET/PUT /ui} endpoints, latest UI/State
 * snapshot loading, and the {@code /edit-ui} Gemini generation + Phase 3 persistence flow.
 *
 * <p>Intentionally has no class-level {@code @Transactional} so Phase 2 Gemini calls in
 * {@link #generateUi} never hold a database connection.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatUiService {

    private static final String EMPTY_STATE_JSON = "{}";
    private static final String FALLBACK_MESSAGE =
            "Mình chưa tạo được cấu trúc giao diện hợp lệ lần này. Bạn hãy thử diễn đạt lại yêu cầu /edit-ui ngắn gọn hơn nhé.";

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatUiRepository chatUiRepository;
    private final ChatStateRepository chatStateRepository;
    private final LlmClient llmClient;
    private final A2uiYamlCodec yamlCodec;
    private final UiValidator uiValidator;
    private final ReactUiConverter reactUiConverter;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;

    /**
     * Reads the {@code chat_ui} record attached to a message within a session.
     *
     * @param sessionId owning session identifier
     * @param messageId target message identifier
     * @return current UI payload (with {@code reactTree}) and version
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
     * Creates or replaces the full {@code chat_ui} layout for an AI message via REST.
     *
     * <p>On first creation, automatically initializes the paired 1-to-1 {@code chat_state} record
     * as {@code {}} in the same transaction so the pair is never half-initialized.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement request containing optional {@code baseVersion} and full UI JSON
     * @return persisted UI payload and updated version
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
                // Pair 1-to-1 chat_state immediately so GET/PUT /state works right away.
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
     * Loads the most recent {@code chat_ui} and paired {@code chat_state} in a session as an
     * immutable value snapshot (no JPA entities attached).
     *
     * @param sessionId owning session identifier
     * @return latest {@link UiSnapshot}, or {@code null} if the session has no UI yet
     */
    UiSnapshot loadLatestSnapshot(UUID sessionId) {
        List<ChatUi> latestList = chatUiRepository.findLatestBySessionId(sessionId, PageRequest.of(0, 1));
        if (latestList.isEmpty()) {
            return null;
        }
        ChatUi ui = latestList.getFirst();
        ChatState state = chatStateRepository.findById(ui.getMessageId()).orElse(null);
        JsonNode uiNode = parseStoredJson(ui.getUiJson());
        JsonNode stateNode = state != null ? parseStoredJson(state.getStateJson()) : jsonMapper.createObjectNode();
        Long stateVersion = state != null ? state.getVersion() : null;
        return new UiSnapshot(ui.getMessageId(), uiNode, stateNode, stateVersion);
    }

    /**
     * Phase 2 (outside transaction): calls Gemini for an {@code /edit-ui} turn with up to 1 repair
     * retry and dry-run validates the resulting UI graph before Phase 3 persistence.
     *
     * @param sessionId session identifier for logging
     * @param chronologicalHistory ordered conversation history including the {@code /edit-ui} turn
     * @param latestSnapshot existing UI/State snapshot in the session, or {@code null} on first UI
     * @return {@link UiTurnOutcome} carrying prose and optional validated {@link DecodedUiBlock}
     */
    UiTurnOutcome generateUi(UUID sessionId, List<ChatMessage> chronologicalHistory, UiSnapshot latestSnapshot) {
        String snapshotYaml = latestSnapshot == null
                ? null
                : yamlCodec.encodeSnapshot(latestSnapshot.ui(), latestSnapshot.state());
        LlmReply reply = llmClient.completeWithSystem(
                sessionId, chronologicalHistory, llmClient.uiSystemPrompt(), snapshotYaml);

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SplitReply split = yamlCodec.splitReply(reply.text(), reply.truncated(), "Đã cập nhật giao diện.");
                if (split.yamlContent() == null) {
                    throw new CodecException("Thiếu khối ```a2ui-yaml cho lệnh /edit-ui");
                }
                DecodedUiBlock decoded = yamlCodec.decodeUiBlock(split.yamlContent());
                // Dry-run materialization and validation before entering Phase 3 transaction.
                materializeDraft(decoded, latestSnapshot);
                return new UiTurnOutcome(split.prose(), decoded);
            } catch (CodecException | InvalidInputException ex) {
                log.warn("Invalid /edit-ui YAML on attempt={} sessionId={}: {}",
                        attempt + 1, sessionId, ex.getMessage());
                if (attempt == 1) {
                    break;
                }
                try {
                    reply = llmClient.completeRepair(
                            sessionId,
                            chronologicalHistory,
                            llmClient.uiSystemPrompt(),
                            snapshotYaml,
                            reply.text(),
                            "Khối a2ui-yaml bị lỗi: " + ex.getMessage()
                                    + ". Hãy gửi lại đúng 1 khối ```a2ui-yaml dạng block không dùng {} hay [] đã sửa lỗi.");
                } catch (AppException llmErr) {
                    log.warn("Repair LLM call failed for /edit-ui sessionId={} code={}",
                            sessionId, llmErr.getErrorCode());
                    break;
                }
            }
        }
        return new UiTurnOutcome(FALLBACK_MESSAGE, null);
    }

    /**
     * Phase 3 (must run inside an active transaction): re-reads the latest snapshot so any user
     * {@code PUT /state} edits during Phase 2 are preserved when {@code s:} is omitted, then saves
     * {@code chat_ui} and {@code chat_state} atomically under {@code aiMessageId}.
     *
     * @param sessionId owning session identifier
     * @param aiMessageId identifier of the newly saved AI {@link ChatMessage}
     * @param uiBlock validated decoded UI block from Phase 2
     * @return persisted {@link UiResponse} and {@link StateResponse}
     */
    UiPersistResult persistGeneratedUi(UUID sessionId, UUID aiMessageId, DecodedUiBlock uiBlock) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatUiService.persistGeneratedUi must run inside Phase 3 transaction");

        // Re-read latest snapshot inside Phase 3 so any user PUT /state during Phase 2 is preserved.
        UiSnapshot freshBase = loadLatestSnapshot(sessionId);
        UiDraft draft = materializeDraft(uiBlock, freshBase);

        Instant now = Instant.now();
        ChatUi savedUi = chatUiRepository.saveAndFlush(
                new ChatUi(aiMessageId, serializeJson(draft.ui()), now));
        ChatState savedState = chatStateRepository.saveAndFlush(
                new ChatState(aiMessageId, serializeJson(draft.state()), now));

        return new UiPersistResult(
                toUiResponse(savedUi, draft.ui()),
                new StateResponse(savedState.getMessageId(), savedState.getVersion(), draft.state(), savedState.getUpdatedAt()));
    }

    private UiDraft materializeDraft(DecodedUiBlock block, UiSnapshot base) {
        uiValidator.validateUi(block.ui());

        JsonNode finalState;
        if (block.statePresent()) {
            uiValidator.validateStateObject(block.state());
            finalState = block.state();
        } else {
            finalState = base != null ? base.state() : jsonMapper.createObjectNode();
        }
        return new UiDraft(block.ui(), finalState);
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

    private UiResponse toUiResponse(ChatUi ui, JsonNode parsedUi) {
        return new UiResponse(
                ui.getMessageId(),
                ui.getVersion(),
                parsedUi,
                reactUiConverter.toReactTree(parsedUi),
                ui.getUpdatedAt());
    }

    /**
     * Immutable snapshot of the latest UI and state in a session, safe to carry across phases.
     */
    record UiSnapshot(UUID messageId, JsonNode ui, JsonNode state, Long stateVersion) {
    }

    /**
     * Phase 2 result of an {@code /edit-ui} turn ({@code uiBlock} is {@code null} on fallback).
     */
    record UiTurnOutcome(String prose, DecodedUiBlock uiBlock) {
    }

    /**
     * Phase 3 persisted UI and state payloads returned to the client.
     */
    record UiPersistResult(UiResponse ui, StateResponse state) {
    }

    private record UiDraft(JsonNode ui, JsonNode state) {
    }
}
