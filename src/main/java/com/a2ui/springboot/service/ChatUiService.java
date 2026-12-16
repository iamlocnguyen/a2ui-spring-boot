package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.ReplaceUiRequest;
import com.a2ui.springboot.dto.StatePatchPayload;
import com.a2ui.springboot.dto.StateResponse;
import com.a2ui.springboot.dto.UiPatchPayload;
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
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedUiBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedUiPatchBlock;
import com.a2ui.springboot.service.UiPatcher.UiPatchResult;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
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
 * snapshot loading, dry-run UI validation, and Phase 3 persistence.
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
    private final ReactUiConverter reactUiConverter;
    private final UserDbService userDbService;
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
        log.info("Fetched chat_ui sessionId={} messageId={}", sessionId, messageId);
        return toUiResponse(ui, parseStoredJson(ui.getUiJson()));
    }

    /**
     * Creates (and initializes an empty {@code chat_state}) or replaces the full {@code chat_ui}
     * layout for an AI message via REST using Last-Write-Wins semantics.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement request containing full UI JSON
     * @return persisted UI payload
     */
    public UiResponse replaceUi(UUID sessionId, UUID messageId, ReplaceUiRequest request) {
        uiValidator.validateUi(request.ui());
        String serialized = serializeJson(request.ui());

        UiResponse result = transactionTemplate.execute(status -> {
            requireOwnedAiMessage(sessionId, messageId);
            Instant now = Instant.now();
            ChatUi existing = chatUiRepository.findById(messageId).orElse(null);

            if (existing == null) {
                ChatUi createdUi = chatUiRepository.saveAndFlush(new ChatUi(messageId, serialized, now));
                // Pair 1-to-1 chat_state immediately so GET/PUT /state works right away.
                chatStateRepository.saveAndFlush(new ChatState(messageId, EMPTY_STATE_JSON, now));
                log.info("Created chat_ui + empty chat_state sessionId={} messageId={} uiBytes={}",
                        sessionId, messageId, serialized.length());
                return toUiResponse(createdUi, request.ui());
            }

            existing.replaceUi(serialized, now);
            ChatUi saved = chatUiRepository.saveAndFlush(existing);
            log.info("Replaced chat_ui sessionId={} messageId={} uiBytes={}",
                    sessionId, messageId, serialized.length());
            return toUiResponse(saved, request.ui());
        });
        if (result == null) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
        return result;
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
        return new UiSnapshot(ui.getMessageId(), uiNode, stateNode);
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
        return persistGeneratedUi(sessionId, aiMessageId, uiBlock, null, null, null);
    }

    /**
     * Phase 3 (must run inside an active transaction): re-reads the latest snapshot so any user
     * {@code PUT /state} edits during Phase 2 are preserved when {@code s:} is omitted, then saves
     * {@code chat_ui} (plus optional live query metadata) and {@code chat_state} atomically under
     * {@code aiMessageId}.
     *
     * @param sessionId owning session identifier
     * @param aiMessageId identifier of the newly saved AI {@link ChatMessage}
     * @param uiBlock validated decoded UI block from Phase 2
     * @param sourceDbKey optional user DB key recorded from Phase 2 tool queries
     * @param sourceSql optional {@code SELECT} SQL recorded from Phase 2 tool queries
     * @param sourceBindKey optional state bind key for query rows
     * @return persisted {@link UiResponse} and {@link StateResponse}
     */
    UiPersistResult persistGeneratedUi(
            UUID sessionId,
            UUID aiMessageId,
            DecodedUiBlock uiBlock,
            String sourceDbKey,
            String sourceSql,
            String sourceBindKey) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatUiService.persistGeneratedUi must run inside Phase 3 transaction");

        // Re-read latest snapshot inside Phase 3 so any user PUT /state during Phase 2 is preserved.
        UiSnapshot freshBase = loadLatestSnapshot(sessionId);
        UiDraft draft = materializeDraft(uiBlock, freshBase);

        Instant now = Instant.now();
        ChatUi newUi = new ChatUi(aiMessageId, serializeJson(draft.ui()), now);
        if (sourceDbKey != null && sourceSql != null) {
            String resolvedBindKey = (sourceBindKey != null && !sourceBindKey.isBlank())
                    ? sourceBindKey
                    : SavedUiService.resolveDataBindKey(draft.ui(), draft.state()).orElse(null);
            if (resolvedBindKey != null) {
                newUi.attachSourceQuery(sourceDbKey, sourceSql, resolvedBindKey);
            }
        }
        ChatUi savedUi = chatUiRepository.saveAndFlush(newUi);
        ChatState savedState = chatStateRepository.saveAndFlush(
                new ChatState(aiMessageId, serializeJson(draft.state()), now));

        return new UiPersistResult(
                toUiResponse(savedUi, draft.ui()),
                new StateResponse(savedState.getMessageId(), draft.state(), savedState.getUpdatedAt()));
    }

    /**
     * Validates a decoded UI block against graph/whitelist rules and dry-run materializes its
     * combined UI + state draft before entering Phase 3 persistence.
     *
     * @param block decoded UI block from YAML
     * @param base latest persisted UI/state snapshot (nullable)
     */
    void validateDraft(DecodedUiBlock block, UiSnapshot base) {
        materializeDraft(block, base);
    }

    /**
     * Dry-run validates an incremental UI patch block (and optional state merge patch) against the
     * Phase 1 snapshot before entering Phase 3 persistence.
     *
     * @param patchBlock decoded incremental UI patch operations and optional state merge patch
     * @param base latest persisted UI/state snapshot
     * @return {@link UiPatchResult} holding the dry-run patched canonical UI
     */
    UiPatchResult validatePatchDraft(DecodedUiPatchBlock patchBlock, UiSnapshot base) {
        if (base == null || base.ui() == null) {
            throw new InvalidInputException(
                    "Phiên chat chưa có giao diện nào để áp dụng patch; hãy tạo u: trước");
        }
        UiPatchResult uiResult = uiPatcher.applyUiOps(base.ui(), patchBlock.ops());
        if (patchBlock.statePatchPresent()) {
            uiPatcher.applyStateMergePatch(base.state(), patchBlock.statePatch());
        }
        return uiResult;
    }

    /**
     * Phase 3 (must run inside an active transaction): re-reads the latest snapshot so any user
     * {@code PUT /state} edits during Phase 2 are preserved, applies the UI patch operations and
     * optional state merge patch, persists full {@code chat_ui}/{@code chat_state} snapshots under
     * {@code aiMessageId}, and returns the minimal sanitized patch payloads for the client.
     *
     * @param sessionId owning session identifier
     * @param aiMessageId identifier of the newly saved AI {@link ChatMessage}
     * @param patchBlock validated incremental UI patch block
     * @param sourceDbKey optional user DB key recorded from Phase 2 tool queries
     * @param sourceSql optional {@code SELECT} SQL recorded from Phase 2 tool queries
     * @param sourceBindKey optional state bind key for query rows
     * @return persisted {@link UiPatchPersistResult} containing sanitized {@code uiPatch} and optional {@code statePatch}
     */
    UiPatchPersistResult persistPatchedUi(
            UUID sessionId,
            UUID aiMessageId,
            DecodedUiPatchBlock patchBlock,
            String sourceDbKey,
            String sourceSql,
            String sourceBindKey) {
        Assert.state(TransactionSynchronizationManager.isActualTransactionActive(),
                "ChatUiService.persistPatchedUi must run inside Phase 3 transaction");

        UiSnapshot freshBase = loadLatestSnapshot(sessionId);
        if (freshBase == null || freshBase.ui() == null) {
            throw new InvalidInputException("Không tìm thấy giao diện nền để áp dụng patch");
        }

        UiPatchResult uiResult = uiPatcher.applyUiOps(freshBase.ui(), patchBlock.ops());
        JsonNode finalState;
        StatePatchPayload statePatchPayload = null;
        if (patchBlock.statePatchPresent()) {
            finalState = uiPatcher.applyStateMergePatch(freshBase.state(), patchBlock.statePatch());
            statePatchPayload = new StatePatchPayload(aiMessageId, patchBlock.statePatch());
        } else {
            finalState = freshBase.state() != null ? freshBase.state() : jsonMapper.createObjectNode();
        }

        Instant now = Instant.now();
        ChatUi newUi = new ChatUi(aiMessageId, serializeJson(uiResult.updatedUi()), now);
        if (sourceDbKey != null && sourceSql != null) {
            String resolvedBindKey = (sourceBindKey != null && !sourceBindKey.isBlank())
                    ? sourceBindKey
                    : SavedUiService.resolveDataBindKey(uiResult.updatedUi(), finalState).orElse(null);
            if (resolvedBindKey != null) {
                newUi.attachSourceQuery(sourceDbKey, sourceSql, resolvedBindKey);
            }
        } else {
            chatUiRepository.findById(freshBase.messageId()).ifPresent(prevUi -> {
                if (prevUi.getSourceDbKey() != null && prevUi.getSourceSql() != null) {
                    newUi.attachSourceQuery(
                            prevUi.getSourceDbKey(),
                            prevUi.getSourceSql(),
                            prevUi.getSourceBindKey());
                }
            });
        }

        chatUiRepository.saveAndFlush(newUi);
        chatStateRepository.saveAndFlush(new ChatState(aiMessageId, serializeJson(finalState), now));

        return new UiPatchPersistResult(
                new UiPatchPayload(freshBase.messageId(), aiMessageId, uiResult.reactOps()),
                statePatchPayload);
    }

    private UiDraft materializeDraft(DecodedUiBlock block, UiSnapshot base) {
        uiValidator.validateUi(block.ui());
        userDbService.validateDeclaredDbActionsInUi(block.ui());

        JsonNode finalState;
        if (block.statePresent()) {
            uiValidator.validateStateObject(block.state());
            finalState = block.state();
        } else {
            finalState = base != null ? base.state() : jsonMapper.createObjectNode();
        }
        return new UiDraft(block.ui(), finalState);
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

    private UiResponse toUiResponse(ChatUi ui, JsonNode parsedUi) {
        return new UiResponse(
                ui.getMessageId(),
                parsedUi,
                reactUiConverter.toReactTree(parsedUi),
                ui.getUpdatedAt());
    }

    /**
     * Immutable snapshot of the latest UI and state in a session, safe to carry across phases.
     */
    record UiSnapshot(UUID messageId, JsonNode ui, JsonNode state) {
    }

    /**
     * Phase 3 persisted UI and state payloads returned to the client.
     */
    record UiPersistResult(UiResponse ui, StateResponse state) {
    }

    /**
     * Phase 3 persisted incremental UI/state patch payloads returned to the client.
     */
    record UiPatchPersistResult(UiPatchPayload uiPatch, StatePatchPayload statePatch) {
    }

    private record UiDraft(JsonNode ui, JsonNode state) {
    }
}
