package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.MessageResponse;
import com.a2ui.springboot.dto.SendMessageRequest;
import com.a2ui.springboot.dto.SendMessageResponse;
import com.a2ui.springboot.dto.SessionResponse;
import com.a2ui.springboot.dto.StatePatchPayload;
import com.a2ui.springboot.dto.StateResponse;
import com.a2ui.springboot.dto.UiActionRequest;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.MessageRole;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.exception.ResourceNotFoundException;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.ChatUiRepository;
import com.a2ui.springboot.service.A2uiYamlCodec.CodecException;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedAutoBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedUiBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedUiPatchBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.SplitReply;
import com.a2ui.springboot.service.ChatUiService.UiPatchPersistResult;
import com.a2ui.springboot.service.ChatUiService.UiPersistResult;
import com.a2ui.springboot.service.ChatUiService.UiSnapshot;
import com.a2ui.springboot.service.LlmClient.LlmReply;
import com.a2ui.springboot.service.SavedUiService.ReplayedTemplate;
import com.a2ui.springboot.service.UiPatcher.UiPatchResult;
import com.a2ui.springboot.service.UserDbService.ActionDbResult;
import com.a2ui.springboot.service.UserDbService.QueryResult;
import com.a2ui.springboot.service.UserDbService.RecordedQuery;
import com.a2ui.springboot.service.UserDbService.SqlKind;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Orchestrates session CRUD, chat history listing, unified {@code AUTO} / slash-command routing,
 * interactive UI action turns, and the 3-phase {@link TransactionTemplate} persistence flow shared
 * by both synchronous REST and streaming SSE turns.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    private static final String DEFAULT_TITLE = "Phiên chat mới";
    private static final int MAX_TITLE_LENGTH = 120;
    private static final int MAX_CONTENT_LENGTH = 2000;
    private static final String CMD_EDIT_UI = "/edit-ui";
    private static final String CMD_EDIT_STATE = "/edit-state";

    private static final String DEFAULT_PROSE_AUTO = "Đã cập nhật.";
    private static final String DEFAULT_PROSE_EDIT_UI = "Đã cập nhật giao diện.";
    private static final String DEFAULT_PROSE_EDIT_STATE = "Đã cập nhật trạng thái.";

    private static final String FALLBACK_EDIT_UI =
            "Mình chưa tạo được cấu trúc giao diện hợp lệ lần này. Bạn hãy thử diễn đạt lại yêu cầu /edit-ui ngắn gọn hơn nhé.";
    private static final String FALLBACK_EDIT_STATE =
            "Mình chưa cập nhật được trạng thái hợp lệ lần này. Bạn hãy thử lại lệnh /edit-state rõ hơn nhé.";
    private static final String FALLBACK_AUTO =
            "Mình gặp trục trặc khi dựng giao diện lần này. Bạn hãy mô tả lại ngắn gọn hơn nhé.";

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatUiRepository chatUiRepository;
    private final LlmClient llmClient;
    private final A2uiYamlCodec yamlCodec;
    private final ChatUiService chatUiService;
    private final ChatStateService chatStateService;
    private final UserDbService userDbService;
    private final SavedUiService savedUiService;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;

    private final ConcurrentHashMap<UUID, Object> activeSessions = new ConcurrentHashMap<>();

    /**
     * Creates a new chat session with an optional normalized title.
     *
     * @param rawTitle optional title (defaults to {@code "Phiên chat mới"} when blank)
     * @return created session summary
     */
    @Transactional
    public SessionResponse createSession(String rawTitle) {
        String title = normalizeTitle(rawTitle);
        ChatSession saved = sessionRepository.save(
                new ChatSession(UUID.randomUUID(), title, Instant.now()));
        log.info("Created chat session id={} titleLength={}", saved.getId(), saved.getTitle().length());
        return toSessionResponse(saved);
    }

    /**
     * Lists all chat sessions ordered from newest to oldest.
     *
     * @return session summaries
     */
    @Transactional(readOnly = true)
    public List<SessionResponse> listSessions() {
        List<SessionResponse> sessions = sessionRepository.findAllByOrderByCreatedAtDesc()
                .stream()
                .map(ChatService::toSessionResponse)
                .toList();
        log.info("Listed chat sessions count={}", sessions.size());
        return sessions;
    }

    /**
     * Deletes a session and all its messages (database {@code ON DELETE CASCADE} removes paired
     * {@code chat_ui} and {@code chat_state} rows automatically).
     *
     * @param sessionId identifier of the session to delete
     */
    @Transactional
    public void deleteSession(UUID sessionId) {
        requireSession(sessionId);
        messageRepository.deleteBySessionId(sessionId);
        sessionRepository.deleteById(sessionId);
        log.info("Deleted chat session id={}", sessionId);
    }

    /**
     * Lists all messages in a session in chronological order with a lightweight {@code hasUi} flag.
     *
     * @param sessionId identifier of the session
     * @return ordered list of messages
     */
    @Transactional(readOnly = true)
    public List<MessageResponse> listMessages(UUID sessionId) {
        requireSession(sessionId);
        // Load UI flags in a single lightweight ID-only query to avoid N+1 and large JSON reads.
        Set<UUID> uiMessageIds = chatUiRepository.findMessageIdsBySessionId(sessionId);
        List<MessageResponse> messages = messageRepository.findBySessionIdOrderByCreatedAtAscIdAsc(sessionId)
                .stream()
                .map(msg -> toMessageResponse(msg, uiMessageIds.contains(msg.getId())))
                .toList();
        log.info("Listed messages sessionId={} count={} withUi={}", sessionId, messages.size(), uiMessageIds.size());
        return messages;
    }

    /**
     * Sends a text-only user message synchronously (backward-compatible helper).
     *
     * @param sessionId owning session identifier
     * @param rawContent raw message content
     * @return saved user message, AI message, and optional {@code ui}/{@code state} payloads
     */
    public SendMessageResponse sendMessage(UUID sessionId, String rawContent) {
        return sendMessage(sessionId, new SendMessageRequest(rawContent, null));
    }

    /**
     * Sends a user message or UI action synchronously across {@code AUTO}, {@code /edit-ui}, or
     * {@code /edit-state} using the 3-phase {@link TransactionTemplate} lifecycle.
     *
     * @param sessionId owning session identifier
     * @param request request carrying user {@code content} and/or {@code action}
     * @return saved user message, AI message, and optional {@code ui}/{@code state} payloads
     */
    public SendMessageResponse sendMessage(UUID sessionId, SendMessageRequest request) {
        if (sessionId == null) {
            throw ResourceNotFoundException.chatSession();
        }
        llmClient.requireConfigured();

        Object lockToken = acquireSessionLock(sessionId);
        long startNanos = System.nanoTime();
        try {
            PreparedTurn turn = preparePhase1(sessionId, request);
            log.info("Sending message sessionId={} route={} hasAction={} contentLength={}",
                    sessionId, turn.route(), request.action() != null, turn.userMessage().getContent().length());

            Phase2Result phase2 = executeSyncPhase2(turn);
            SendMessageResponse response = commitPhase3(turn, phase2);

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("Completed message exchange sessionId={} route={} userMsgId={} aiMsgId={} hasUi={} elapsedMs={}",
                    sessionId, turn.route(), response.userMessage().id(),
                    response.aiMessage().id(), response.aiMessage().hasUi(), elapsedMs);
            return response;
        } finally {
            userDbService.clearSessionQuery(sessionId);
            releaseSessionLock(sessionId, lockToken);
        }
    }

    /**
     * Acquires the per-session concurrency lock using an ownership token so only the acquiring
     * execution path can release it.
     *
     * @param sessionId session identifier to lock
     * @return ownership token for {@link #releaseSessionLock}
     * @throws AppException with {@link ErrorCode#SESSION_BUSY} if a turn is already active
     */
    Object acquireSessionLock(UUID sessionId) {
        if (sessionId == null) {
            throw ResourceNotFoundException.chatSession();
        }
        Object token = new Object();
        if (activeSessions.putIfAbsent(sessionId, token) != null) {
            throw new AppException(ErrorCode.SESSION_BUSY);
        }
        return token;
    }

    /**
     * Releases the per-session concurrency lock only if {@code token} still owns it.
     *
     * @param sessionId session identifier
     * @param token ownership token returned by {@link #acquireSessionLock}
     */
    void releaseSessionLock(UUID sessionId, Object token) {
        if (sessionId != null && token != null) {
            activeSessions.remove(sessionId, token);
        }
    }

    /**
     * Phase 1 (short transaction): validates session, action ownership/freshness, persists any
     * inline action state, saves the user message, and reads chronological history + latest UI/state
     * snapshot.
     *
     * @param sessionId owning session identifier
     * @param request incoming chat or action payload
     * @return immutable {@link PreparedTurn} context for Phase 2
     */
    PreparedTurn preparePhase1(UUID sessionId, SendMessageRequest request) {
        if (request == null) {
            throw new InvalidInputException("Dữ liệu gửi lên không được để trống");
        }
        PreparedTurn turn = transactionTemplate.execute(status -> {
            requireSession(sessionId);

            if (request.action() != null) {
                return prepareActionTurnInTx(sessionId, request);
            }

            String content = normalizeContent(request.content());
            RouteCommand command = parseCommand(content);
            UiSnapshot latestSnapshot = chatUiService.loadLatestSnapshot(sessionId);
            if (command.route() == ChatRoute.EDIT_STATE && latestSnapshot == null) {
                throw new InvalidInputException(
                        "Phiên chat chưa có giao diện nào để chỉnh sửa trạng thái, hãy dùng /edit-ui trước");
            }

            ChatMessage userMessage = messageRepository.save(
                    new ChatMessage(UUID.randomUUID(), sessionId, MessageRole.USER, content, Instant.now()));
            List<ChatMessage> chronological =
                    messageRepository.findBySessionIdOrderByCreatedAtAscIdAsc(sessionId);
            String snapshotYaml = latestSnapshot == null
                    ? null
                    : yamlCodec.encodeSnapshot(latestSnapshot.ui(), latestSnapshot.state());
            return new PreparedTurn(
                    sessionId, command.route(), userMessage, chronological, latestSnapshot, snapshotYaml, null, null, null);
        });
        if (turn == null) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
        return turn;
    }

    /**
     * Phase 3 (short transaction): locks the session {@code FOR SHARE}, persists the AI message
     * and any validated {@code chat_ui} / {@code chat_state} updates atomically.
     *
     * @param turn context prepared in Phase 1
     * @param phase2 validated prose and optional UI/state output from Phase 2
     * @return complete {@link SendMessageResponse}
     */
    SendMessageResponse commitPhase3(PreparedTurn turn, Phase2Result phase2) {
        SendMessageResponse response = transactionTemplate.execute(status -> {
            if (sessionRepository.findByIdForShare(turn.sessionId()).isEmpty()) {
                throw ResourceNotFoundException.chatSession();
            }
            Instant aiCreatedAt = ensureAfter(Instant.now(), turn.userMessage().getCreatedAt());
            ChatMessage aiMessage = messageRepository.save(
                    new ChatMessage(UUID.randomUUID(), turn.sessionId(), MessageRole.AI, phase2.prose(), aiCreatedAt));

            return persistPhase3Artifacts(turn, phase2, aiMessage);
        });
        if (response == null) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
        return response;
    }

    /**
     * Evaluates a parsed {@link SplitReply} against the active route's contract (AUTO, /edit-ui, or
     * /edit-state), validating UI graph or state object and skipping no-op snapshot duplicates.
     *
     * @param route active turn route
     * @param split separated prose and optional YAML body
     * @param latestSnapshot snapshot captured in Phase 1 (nullable)
     * @return validated {@link Phase2Result}
     * @throws CodecException or {@link InvalidInputException} if YAML or structure violates rules
     */
    Phase2Result evaluateSplitReply(ChatRoute route, SplitReply split, UiSnapshot latestSnapshot) {
        return switch (route) {
            case AUTO -> evaluateAutoReply(split, latestSnapshot);
            case EDIT_UI -> {
                if (split.yamlContent() == null) {
                    throw new CodecException("Thiếu khối ```a2ui-yaml cho lệnh /edit-ui");
                }
                DecodedAutoBlock decoded = yamlCodec.decodeEditUiBlock(split.yamlContent());
                if (decoded.isUi()) {
                    chatUiService.validateDraft(decoded.uiBlock(), latestSnapshot);
                    yield Phase2Result.forUi(split.prose(), decoded.uiBlock());
                }
                chatUiService.validatePatchDraft(decoded.uiPatchBlock(), latestSnapshot);
                yield Phase2Result.forUiPatch(split.prose(), decoded.uiPatchBlock());
            }
            case EDIT_STATE -> {
                if (split.yamlContent() == null) {
                    throw new CodecException("Thiếu khối ```a2ui-yaml cho lệnh /edit-state");
                }
                ObjectNode statePatch = yamlCodec.decodeStatePatch(split.yamlContent());
                chatStateService.validatePatch(latestSnapshot, statePatch);
                yield Phase2Result.forStatePatch(split.prose(), statePatch);
            }
        };
    }

    String systemPromptFor(ChatRoute route) {
        return switch (route) {
            case AUTO -> llmClient.autoSystemPrompt();
            case EDIT_UI -> llmClient.uiSystemPrompt();
            case EDIT_STATE -> llmClient.stateSystemPrompt();
        };
    }

    String defaultProseFor(ChatRoute route) {
        return switch (route) {
            case AUTO -> DEFAULT_PROSE_AUTO;
            case EDIT_UI -> DEFAULT_PROSE_EDIT_UI;
            case EDIT_STATE -> DEFAULT_PROSE_EDIT_STATE;
        };
    }

    String fallbackMessageFor(ChatRoute route) {
        return switch (route) {
            case AUTO -> FALLBACK_AUTO;
            case EDIT_UI -> FALLBACK_EDIT_UI;
            case EDIT_STATE -> FALLBACK_EDIT_STATE;
        };
    }

    static MessageResponse toMessageResponse(ChatMessage message, boolean hasUi) {
        return new MessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getRole(),
                message.getContent(),
                message.getCreatedAt(),
                hasUi);
    }

    private PreparedTurn prepareActionTurnInTx(UUID sessionId, SendMessageRequest request) {
        UiActionRequest action = request.action();
        ChatMessage targetMessage = messageRepository.findById(action.messageId())
                .orElseThrow(ResourceNotFoundException::chatUi);
        if (!sessionId.equals(targetMessage.getSessionId())) {
            throw ResourceNotFoundException.chatUi();
        }

        UiSnapshot latestSnapshot = chatUiService.loadLatestSnapshot(sessionId);
        if (latestSnapshot == null) {
            throw ResourceNotFoundException.chatUi();
        }
        if (!action.messageId().equals(latestSnapshot.messageId())) {
            throw new AppException(ErrorCode.STALE_UI);
        }

        String buttonLabel = validateActionComponent(latestSnapshot.ui(), action);
        JsonNode declaredDbAction = extractDeclaredDbAction(latestSnapshot.ui(), action.sourceComponentId());
        // Save the latest client form state immediately in Phase 1 so Gemini or direct DB action sees exact inputs.
        chatStateService.overwriteStateInTx(latestSnapshot.messageId(), action.state());
        UiSnapshot freshSnapshot = new UiSnapshot(
                latestSnapshot.messageId(), latestSnapshot.ui(), action.state());

        String displayContent;
        if (request.content() != null && !request.content().isBlank()) {
            displayContent = normalizeContent(request.content());
        } else {
            String rawLabel = buttonLabel != null ? buttonLabel : action.name().trim();
            displayContent = clampContent("▶ " + rawLabel);
        }

        ChatMessage userMessage = messageRepository.save(
                new ChatMessage(UUID.randomUUID(), sessionId, MessageRole.USER, displayContent, Instant.now()));
        List<ChatMessage> chronological =
                messageRepository.findBySessionIdOrderByCreatedAtAscIdAsc(sessionId);
        String snapshotYaml = yamlCodec.encodeSnapshot(freshSnapshot.ui(), freshSnapshot.state());
        String actionContext = buildActionContext(action, buttonLabel);
        return new PreparedTurn(
                sessionId,
                ChatRoute.AUTO,
                userMessage,
                chronological,
                freshSnapshot,
                snapshotYaml,
                actionContext,
                declaredDbAction,
                action.payload());
    }

    private static JsonNode extractDeclaredDbAction(JsonNode ui, String sourceComponentId) {
        JsonNode nodes = ui != null ? ui.get("nodes") : null;
        JsonNode component = nodes != null ? nodes.get(sourceComponentId) : null;
        JsonNode action = component != null ? component.get("action") : null;
        JsonNode db = action != null && action.isObject() ? action.get("db") : null;
        return db != null && db.isObject() ? db.deepCopy() : null;
    }

    private String validateActionComponent(JsonNode ui, UiActionRequest action) {
        JsonNode nodes = ui != null ? ui.get("nodes") : null;
        JsonNode component = nodes != null ? nodes.get(action.sourceComponentId()) : null;
        if (component == null || !component.isObject()) {
            throw new InvalidInputException("Component kích hoạt hành động không tồn tại trong giao diện hiện tại");
        }
        String type = component.path("type").asString("");
        if (!"button".equals(type)) {
            throw new InvalidInputException("Chỉ component button mới được kích hoạt hành động");
        }
        JsonNode declaredAction = component.get("action");
        if (declaredAction != null && declaredAction.isObject()) {
            String declaredName = declaredAction.path("name").asString("");
            if (!declaredName.isBlank() && !declaredName.equals(action.name().trim())) {
                throw new InvalidInputException("Tên hành động không khớp với định nghĩa nút trên giao diện");
            }
        }
        JsonNode props = component.get("props");
        if (props != null && props.isObject()) {
            for (String key : List.of("label", "title", "text")) {
                JsonNode val = props.get(key);
                if (val != null && val.isString() && !val.asString().isBlank()) {
                    return val.asString().trim();
                }
            }
        }
        return null;
    }

    private String buildActionContext(UiActionRequest action, String buttonLabel) {
        StringBuilder sb = new StringBuilder();
        sb.append("sourceComponentId: ").append(action.sourceComponentId()).append('\n');
        sb.append("actionName: ").append(action.name().trim()).append('\n');
        if (buttonLabel != null) {
            sb.append("buttonLabel: ").append(buttonLabel).append('\n');
        }
        if (action.payload() != null && !action.payload().isNull()) {
            try {
                sb.append("payload: ").append(jsonMapper.writeValueAsString(action.payload())).append('\n');
            } catch (JacksonException ignored) {
                // Non-critical payload formatting fallback.
            }
        }
        sb.append("Lưu ý: Dữ liệu state trong <ui_data> là trạng thái mới nhất người dùng vừa gửi kèm hành động này.");
        return sb.toString();
    }

    private Phase2Result executeSyncPhase2(PreparedTurn turn) {
        if (turn.declaredDbAction() != null) {
            return executeDeclaredDbAction(turn);
        }
        Optional<Phase2Result> replayed = tryReplaySavedTemplate(turn);
        if (replayed.isPresent()) {
            return replayed.get();
        }

        String systemPrompt = systemPromptFor(turn.route());
        LlmReply reply = llmClient.completeWithSystem(
                turn.sessionId(),
                turn.chronologicalHistory(),
                systemPrompt,
                turn.snapshotYaml(),
                turn.actionContext());

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SplitReply split = yamlCodec.splitReply(
                        reply.text(), reply.truncated(), defaultProseFor(turn.route()));
                return evaluateSplitReply(turn.route(), split, turn.latestSnapshot());
            } catch (CodecException | InvalidInputException ex) {
                log.warn("Invalid YAML on sync attempt={} route={} sessionId={}: {}",
                        attempt + 1, turn.route(), turn.sessionId(), ex.getMessage());
                if (attempt == 1) {
                    break;
                }
                try {
                    reply = llmClient.completeRepair(
                            turn.sessionId(),
                            turn.chronologicalHistory(),
                            systemPrompt,
                            turn.snapshotYaml(),
                            turn.actionContext(),
                            reply.text(),
                            "Khối a2ui-yaml bị lỗi: " + ex.getMessage()
                                    + ". Hãy gửi lại đúng 1 khối ```a2ui-yaml dạng block không dùng {} hay [] đã sửa lỗi.");
                } catch (AppException llmErr) {
                    log.warn("Repair LLM call failed route={} sessionId={} code={}",
                            turn.route(), turn.sessionId(), llmErr.getErrorCode());
                    break;
                }
            }
        }
        return Phase2Result.textOnly(fallbackMessageFor(turn.route()));
    }

    /**
     * Executes a declarative {@code action.db} operation directly against PostgreSQL without
     * calling Gemini, updating {@code chat_state} on success or returning a friendly error message.
     *
     * @param turn prepared action turn carrying {@code declaredDbAction}
     * @return {@link Phase2Result} for Phase 3 persistence
     */
    Phase2Result executeDeclaredDbAction(PreparedTurn turn) {
        JsonNode dbSpec = turn.declaredDbAction();
        JsonNode baseState = turn.latestSnapshot() != null ? turn.latestSnapshot().state() : null;
        ActionDbResult res = userDbService.executeDeclaredAction(dbSpec, baseState, turn.actionPayload());
        if (!res.success()) {
            return Phase2Result.textOnly(res.message());
        }

        ObjectNode nextState = baseState instanceof ObjectNode obj
                ? obj.deepCopy()
                : jsonMapper.createObjectNode();

        if (res.kind() == SqlKind.SELECT) {
            String targetKey = dbSpec.path("target").asString("rows");
            if (targetKey.isBlank()) {
                targetKey = "rows";
            }
            nextState.set(targetKey, jsonMapper.valueToTree(res.rows()));
            nextState.put("rowCount", res.rows().size());
        } else {
            applyClearPaths(nextState, dbSpec.get("clear"));
            String refreshSql = dbSpec.path("refreshSql").asString(null);
            if (refreshSql != null && !refreshSql.isBlank()) {
                String dbKey = userDbService.requireValidDbKey(dbSpec.path("k").asString(null));
                QueryResult refreshed = userDbService.executeSelect(dbKey, refreshSql);
                String targetKey = dbSpec.path("target").asString("rows");
                if (targetKey.isBlank()) {
                    targetKey = "rows";
                }
                nextState.set(targetKey, jsonMapper.valueToTree(refreshed.rows()));
                nextState.put("rowCount", refreshed.rows().size());
            }
        }
        return Phase2Result.forState(res.message(), nextState);
    }

    /**
     * Checks if a normal {@code AUTO} text turn matches a saved UI template and hydrates it directly
     * from the live user database without calling Gemini.
     *
     * @param turn prepared chat turn
     * @return {@link Phase2Result} when a saved template matches
     */
    Optional<Phase2Result> tryReplaySavedTemplate(PreparedTurn turn) {
        if (turn.route() != ChatRoute.AUTO || turn.actionContext() != null || turn.declaredDbAction() != null) {
            return Optional.empty();
        }
        Optional<ReplayedTemplate> match = savedUiService.tryReplayMatch(turn.userMessage().getContent());
        return match.map(tpl -> Phase2Result.forSavedUi(
                tpl.prose(), tpl.uiBlock(), tpl.sourceDbKey(), tpl.sourceSql(), tpl.sourceBindKey()));
    }

    private static void applyClearPaths(ObjectNode state, JsonNode clearNode) {
        if (clearNode == null || !clearNode.isArray()) {
            return;
        }
        for (JsonNode entry : clearNode) {
            if (entry == null || !entry.isString() || entry.asString().isBlank()) {
                continue;
            }
            String path = entry.asString().trim();
            String[] segments = path.split("\\.");
            ObjectNode current = state;
            for (int i = 0; i < segments.length - 1; i++) {
                JsonNode next = current.get(segments[i]);
                if (!(next instanceof ObjectNode nextObj)) {
                    current = null;
                    break;
                }
                current = nextObj;
            }
            if (current != null) {
                current.remove(segments[segments.length - 1]);
            }
        }
    }

    private Phase2Result evaluateAutoReply(SplitReply split, UiSnapshot latestSnapshot) {
        if (split.yamlContent() == null) {
            return Phase2Result.textOnly(split.prose());
        }
        DecodedAutoBlock auto = yamlCodec.decodeAutoBlock(split.yamlContent());
        if (auto.isUi()) {
            DecodedUiBlock uiBlock = auto.uiBlock();
            chatUiService.validateDraft(uiBlock, latestSnapshot);
            if (latestSnapshot != null
                    && yamlCodec.isEquivalentUi(uiBlock, latestSnapshot.ui(), latestSnapshot.state())) {
                return Phase2Result.textOnly(split.prose());
            }
            return Phase2Result.forUi(split.prose(), uiBlock);
        }

        if (auto.isUiPatch()) {
            DecodedUiPatchBlock patchBlock = auto.uiPatchBlock();
            UiPatchResult dryRun = chatUiService.validatePatchDraft(patchBlock, latestSnapshot);
            boolean uiUnchanged = Objects.equals(dryRun.updatedUi(), latestSnapshot.ui());
            boolean stateUnchanged = !patchBlock.statePatchPresent()
                    || Objects.equals(
                            chatStateService.validatePatch(latestSnapshot, patchBlock.statePatch()),
                            latestSnapshot.state());
            if (uiUnchanged && stateUnchanged) {
                return Phase2Result.textOnly(split.prose());
            }
            return Phase2Result.forUiPatch(split.prose(), patchBlock);
        }

        ObjectNode statePatch = auto.statePatch();
        ObjectNode mergedState = chatStateService.validatePatch(latestSnapshot, statePatch);
        if (Objects.equals(mergedState, latestSnapshot.state())) {
            return Phase2Result.textOnly(split.prose());
        }
        return Phase2Result.forStatePatch(split.prose(), statePatch);
    }

    private SendMessageResponse persistPhase3Artifacts(
            PreparedTurn turn,
            Phase2Result phase2,
            ChatMessage aiMessage) {
        if (phase2.uiBlock() != null) {
            RecordedQuery recorded = userDbService.consumeSessionQuery(turn.sessionId()).orElse(null);
            String dbKey = phase2.sourceDbKey() != null
                    ? phase2.sourceDbKey()
                    : (recorded != null ? recorded.dbKey() : null);
            String sql = phase2.sourceSql() != null
                    ? phase2.sourceSql()
                    : (recorded != null ? recorded.sql() : null);
            UiPersistResult persisted = chatUiService.persistGeneratedUi(
                    turn.sessionId(), aiMessage.getId(), phase2.uiBlock(), dbKey, sql, phase2.sourceBindKey());
            return new SendMessageResponse(
                    toMessageResponse(turn.userMessage(), false),
                    toMessageResponse(aiMessage, true),
                    persisted.ui(),
                    persisted.state(),
                    null,
                    null);
        }

        if (phase2.uiPatchBlock() != null) {
            RecordedQuery recorded = userDbService.consumeSessionQuery(turn.sessionId()).orElse(null);
            String dbKey = recorded != null ? recorded.dbKey() : null;
            String sql = recorded != null ? recorded.sql() : null;
            UiPatchPersistResult patched = chatUiService.persistPatchedUi(
                    turn.sessionId(), aiMessage.getId(), phase2.uiPatchBlock(), dbKey, sql, null);
            return new SendMessageResponse(
                    toMessageResponse(turn.userMessage(), false),
                    toMessageResponse(aiMessage, true),
                    null,
                    null,
                    patched.uiPatch(),
                    patched.statePatch());
        }

        if (phase2.fullState() != null) {
            StateResponse persisted = chatStateService.persistGeneratedState(
                    turn.latestSnapshot(), phase2.fullState());
            return new SendMessageResponse(
                    toMessageResponse(turn.userMessage(), false),
                    toMessageResponse(aiMessage, false),
                    null,
                    persisted,
                    null,
                    null);
        }

        if (phase2.statePatch() != null) {
            StatePatchPayload patched = chatStateService.persistPatchedState(
                    turn.latestSnapshot(), phase2.statePatch());
            return new SendMessageResponse(
                    toMessageResponse(turn.userMessage(), false),
                    toMessageResponse(aiMessage, false),
                    null,
                    null,
                    null,
                    patched);
        }

        return new SendMessageResponse(
                toMessageResponse(turn.userMessage(), false),
                toMessageResponse(aiMessage, false),
                null,
                null,
                null,
                null);
    }

    private static RouteCommand parseCommand(String content) {
        if (matchesCommand(content, CMD_EDIT_UI)) {
            String arg = content.substring(CMD_EDIT_UI.length()).trim();
            if (arg.isEmpty()) {
                throw new InvalidInputException("Vui lòng nhập yêu cầu sau lệnh /edit-ui");
            }
            return new RouteCommand(ChatRoute.EDIT_UI, arg);
        }
        if (matchesCommand(content, CMD_EDIT_STATE)) {
            String arg = content.substring(CMD_EDIT_STATE.length()).trim();
            if (arg.isEmpty()) {
                throw new InvalidInputException("Vui lòng nhập yêu cầu sau lệnh /edit-state");
            }
            return new RouteCommand(ChatRoute.EDIT_STATE, arg);
        }
        return new RouteCommand(ChatRoute.AUTO, content);
    }

    private static boolean matchesCommand(String content, String prefix) {
        if (!content.startsWith(prefix)) {
            return false;
        }
        return content.length() == prefix.length() || Character.isWhitespace(content.charAt(prefix.length()));
    }

    private void requireSession(UUID sessionId) {
        if (sessionId == null || !sessionRepository.existsById(sessionId)) {
            throw ResourceNotFoundException.chatSession();
        }
    }

    private static Instant ensureAfter(Instant candidate, Instant previous) {
        Instant minNext = previous.plusNanos(1_000);
        return candidate.isAfter(minNext) ? candidate : minNext;
    }

    private static String normalizeTitle(String rawTitle) {
        if (rawTitle == null) {
            return DEFAULT_TITLE;
        }
        if (rawTitle.indexOf('\u0000') >= 0) {
            throw new InvalidInputException("Tiêu đề chứa ký tự không hợp lệ");
        }
        String trimmed = rawTitle.trim();
        if (trimmed.isEmpty()) {
            return DEFAULT_TITLE;
        }
        if (trimmed.length() > MAX_TITLE_LENGTH) {
            throw new InvalidInputException("Tiêu đề tối đa " + MAX_TITLE_LENGTH + " ký tự");
        }
        return trimmed;
    }

    private static String normalizeContent(String rawContent) {
        if (rawContent == null) {
            throw new InvalidInputException("Nội dung tin nhắn không được để trống");
        }
        if (rawContent.indexOf('\u0000') >= 0) {
            throw new InvalidInputException("Nội dung tin nhắn chứa ký tự không hợp lệ");
        }
        String trimmed = rawContent.trim();
        if (trimmed.isEmpty()) {
            throw new InvalidInputException("Nội dung tin nhắn không được để trống");
        }
        if (trimmed.length() > MAX_CONTENT_LENGTH) {
            throw new InvalidInputException("Nội dung tin nhắn tối đa " + MAX_CONTENT_LENGTH + " ký tự");
        }
        return trimmed;
    }

    private static String clampContent(String rawText) {
        String cleaned = rawText.replace("\u0000", "").trim();
        if (cleaned.length() <= MAX_CONTENT_LENGTH) {
            return cleaned;
        }
        int end = MAX_CONTENT_LENGTH;
        if (Character.isHighSurrogate(cleaned.charAt(end - 1))) {
            end--;
        }
        return cleaned.substring(0, end);
    }

    private static SessionResponse toSessionResponse(ChatSession session) {
        return new SessionResponse(session.getId(), session.getTitle(), session.getCreatedAt());
    }

    enum ChatRoute {
        AUTO,
        EDIT_UI,
        EDIT_STATE
    }

    private record RouteCommand(ChatRoute route, String instruction) {
    }

    record PreparedTurn(
            UUID sessionId,
            ChatRoute route,
            ChatMessage userMessage,
            List<ChatMessage> chronologicalHistory,
            UiSnapshot latestSnapshot,
            String snapshotYaml,
            String actionContext,
            JsonNode declaredDbAction,
            JsonNode actionPayload) {
    }

    record Phase2Result(
            String prose,
            DecodedUiBlock uiBlock,
            DecodedUiPatchBlock uiPatchBlock,
            ObjectNode fullState,
            ObjectNode statePatch,
            String sourceDbKey,
            String sourceSql,
            String sourceBindKey) {
        static Phase2Result textOnly(String prose) {
            return new Phase2Result(prose, null, null, null, null, null, null, null);
        }

        static Phase2Result forUi(String prose, DecodedUiBlock uiBlock) {
            return new Phase2Result(prose, uiBlock, null, null, null, null, null, null);
        }

        static Phase2Result forUiPatch(String prose, DecodedUiPatchBlock uiPatchBlock) {
            return new Phase2Result(prose, null, uiPatchBlock, null, null, null, null, null);
        }

        static Phase2Result forSavedUi(
                String prose,
                DecodedUiBlock uiBlock,
                String sourceDbKey,
                String sourceSql,
                String sourceBindKey) {
            return new Phase2Result(prose, uiBlock, null, null, null, sourceDbKey, sourceSql, sourceBindKey);
        }

        static Phase2Result forState(String prose, ObjectNode fullState) {
            return new Phase2Result(prose, null, null, fullState, null, null, null, null);
        }

        static Phase2Result forStatePatch(String prose, ObjectNode statePatch) {
            return new Phase2Result(prose, null, null, null, statePatch, null, null, null);
        }
    }
}
