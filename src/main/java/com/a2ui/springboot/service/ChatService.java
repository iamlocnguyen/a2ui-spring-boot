package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.MessageResponse;
import com.a2ui.springboot.dto.SendMessageResponse;
import com.a2ui.springboot.dto.SessionResponse;
import com.a2ui.springboot.dto.StateResponse;
import com.a2ui.springboot.dto.UiResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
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
import com.a2ui.springboot.service.A2uiYamlCodec.UiMode;
import com.a2ui.springboot.service.LlmClient.LlmReply;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Coordinates session CRUD, chat history, and 3-branch message routing ({@code NORMAL},
 * {@code /edit-ui}, {@code /edit-state}) using a 3-phase {@link TransactionTemplate} flow so
 * database connections are never held while waiting on Google Gemini.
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

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatUiRepository chatUiRepository;
    private final ChatStateRepository chatStateRepository;
    private final LlmClient llmClient;
    private final A2uiYamlCodec yamlCodec;
    private final UiValidator uiValidator;
    private final UiPatcher uiPatcher;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;

    private final Set<UUID> activeSessions = ConcurrentHashMap.newKeySet();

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
     * Sends a user message and routes it to one of 3 branches:
     * <ul>
     *   <li>{@code /edit-ui <request>}: generates or patches {@code chat_ui} (and paired {@code chat_state})</li>
     *   <li>{@code /edit-state <request>}: patches {@code chat_state} of the latest UI in the session</li>
     *   <li>Normal message: standard text-only LLM reply with zero YAML prompt overhead</li>
     * </ul>
     *
     * @param sessionId owning session identifier
     * @param rawContent raw message content from the user
     * @return saved user message, AI message, and optional {@code ui}/{@code state} payloads
     */
    public SendMessageResponse sendMessage(UUID sessionId, String rawContent) {
        if (sessionId == null) {
            throw ResourceNotFoundException.chatSession();
        }
        String content = normalizeContent(rawContent);
        RouteCommand command = parseCommand(content);
        llmClient.requireConfigured();

        if (!activeSessions.add(sessionId)) {
            throw new AppException(ErrorCode.SESSION_BUSY);
        }

        long startNanos = System.nanoTime();
        log.info("Sending message sessionId={} route={} contentLength={}",
                sessionId, command.route(), content.length());
        try {
            // Phase 1 (short transaction): verify session/preconditions, save user message, read history + latest UI/State
            Phase1Result phase1 = transactionTemplate.execute(status -> {
                requireSession(sessionId);
                UiSnapshot latestSnapshot = command.route() == ChatRoute.NORMAL
                        ? null
                        : loadLatestSnapshot(sessionId);
                if (command.route() == ChatRoute.EDIT_STATE && latestSnapshot == null) {
                    throw new InvalidInputException(
                            "Phiên chat chưa có giao diện nào để chỉnh sửa trạng thái, hãy dùng /edit-ui trước");
                }
                ChatMessage userMessage = messageRepository.save(
                        new ChatMessage(UUID.randomUUID(), sessionId, MessageRole.USER, content, Instant.now()));
                List<ChatMessage> chronological =
                        messageRepository.findBySessionIdOrderByCreatedAtAscIdAsc(sessionId);
                return new Phase1Result(userMessage, chronological, latestSnapshot);
            });

            if (phase1 == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }

            // Phase 2 (outside transaction): call Gemini + decode/dry-run validate YAML (with max 1 retry)
            Phase2Result phase2 = switch (command.route()) {
                case NORMAL -> executeNormalBranch(sessionId, phase1.chronologicalHistory());
                case EDIT_UI -> executeEditUiBranch(sessionId, phase1);
                case EDIT_STATE -> executeEditStateBranch(sessionId, phase1);
            };

            // Phase 3 (short transaction): lock session FOR SHARE, save AI message + chat_ui/chat_state atomically
            SendMessageResponse response = transactionTemplate.execute(status -> {
                if (sessionRepository.findByIdForShare(sessionId).isEmpty()) {
                    throw ResourceNotFoundException.chatSession();
                }
                Instant aiCreatedAt = ensureAfter(Instant.now(), phase1.userMessage().getCreatedAt());
                ChatMessage aiMessage = messageRepository.save(
                        new ChatMessage(UUID.randomUUID(), sessionId, MessageRole.AI, phase2.prose(), aiCreatedAt));

                return persistPhase3Artifacts(sessionId, phase1, phase2, aiMessage);
            });

            if (response == null) {
                throw new AppException(ErrorCode.INTERNAL_ERROR);
            }

            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            log.info("Completed message exchange sessionId={} route={} userMsgId={} aiMsgId={} hasUi={} elapsedMs={}",
                    sessionId, command.route(), phase1.userMessage().getId(),
                    response.aiMessage().id(), response.aiMessage().hasUi(), elapsedMs);
            return response;
        } finally {
            activeSessions.remove(sessionId);
        }
    }

    private Phase2Result executeNormalBranch(UUID sessionId, List<ChatMessage> history) {
        String reply = llmClient.complete(sessionId, history);
        return Phase2Result.textOnly(reply);
    }

    private Phase2Result executeEditUiBranch(UUID sessionId, Phase1Result phase1) {
        String snapshotYaml = phase1.latestSnapshot() == null
                ? null
                : yamlCodec.encodeSnapshot(phase1.latestSnapshot().ui(), phase1.latestSnapshot().state());
        LlmReply reply = llmClient.completeWithSystem(
                sessionId, phase1.chronologicalHistory(), llmClient.uiSystemPrompt(), snapshotYaml);

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SplitReply split = yamlCodec.splitReply(reply.text(), reply.truncated(), "Đã cập nhật giao diện.");
                if (split.yamlContent() == null) {
                    throw new CodecException("Thiếu khối ```a2ui-yaml cho lệnh /edit-ui");
                }
                DecodedUiBlock decoded = yamlCodec.decodeUiBlock(split.yamlContent());
                // Dry-run materialization and validation before entering Phase 3 transaction.
                materializeUiDraft(decoded, phase1.latestSnapshot());
                return Phase2Result.forUi(split.prose(), decoded);
            } catch (CodecException | InvalidInputException ex) {
                log.warn("Invalid /edit-ui YAML on attempt={} sessionId={}: {}",
                        attempt + 1, sessionId, ex.getMessage());
                if (attempt == 1) {
                    break;
                }
                try {
                    reply = llmClient.completeRepair(
                            sessionId,
                            phase1.chronologicalHistory(),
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
        return Phase2Result.textOnly(
                "Mình chưa tạo được cấu trúc giao diện hợp lệ lần này. Bạn hãy thử diễn đạt lại yêu cầu /edit-ui ngắn gọn hơn nhé.");
    }

    private Phase2Result executeEditStateBranch(UUID sessionId, Phase1Result phase1) {
        String snapshotYaml = yamlCodec.encodeSnapshot(
                phase1.latestSnapshot().ui(), phase1.latestSnapshot().state());
        LlmReply reply = llmClient.completeWithSystem(
                sessionId, phase1.chronologicalHistory(), llmClient.stateSystemPrompt(), snapshotYaml);

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                SplitReply split = yamlCodec.splitReply(reply.text(), reply.truncated(), "Đã cập nhật trạng thái.");
                if (split.yamlContent() == null) {
                    throw new CodecException("Thiếu khối ```a2ui-yaml cho lệnh /edit-state");
                }
                ObjectNode statePatch = yamlCodec.decodeStatePatch(split.yamlContent());
                uiPatcher.applyStateMergePatch(phase1.latestSnapshot().state(), statePatch);
                return Phase2Result.forState(split.prose(), statePatch);
            } catch (CodecException | InvalidInputException ex) {
                log.warn("Invalid /edit-state YAML on attempt={} sessionId={}: {}",
                        attempt + 1, sessionId, ex.getMessage());
                if (attempt == 1) {
                    break;
                }
                try {
                    reply = llmClient.completeRepair(
                            sessionId,
                            phase1.chronologicalHistory(),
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
        return Phase2Result.textOnly(
                "Mình chưa cập nhật được trạng thái hợp lệ lần này. Bạn hãy thử lại lệnh /edit-state rõ hơn nhé.");
    }

    private SendMessageResponse persistPhase3Artifacts(
            UUID sessionId,
            Phase1Result phase1,
            Phase2Result phase2,
            ChatMessage aiMessage) {
        if (phase2.uiBlock() != null) {
            // Re-read latest snapshot inside Phase 3 so any user PATCH /state during Phase 2 is preserved.
            UiSnapshot freshBase = loadLatestSnapshot(sessionId);
            UiDraft draft = materializeUiDraft(phase2.uiBlock(), freshBase);

            Instant now = Instant.now();
            ChatUi savedUi = chatUiRepository.saveAndFlush(
                    new ChatUi(aiMessage.getId(), serializeJson(draft.ui()), now));
            ChatState savedState = chatStateRepository.saveAndFlush(
                    new ChatState(aiMessage.getId(), serializeJson(draft.state()), now));

            return new SendMessageResponse(
                    toMessageResponse(phase1.userMessage(), false),
                    toMessageResponse(aiMessage, true),
                    new UiResponse(savedUi.getMessageId(), savedUi.getVersion(), draft.ui(), savedUi.getUpdatedAt()),
                    new StateResponse(savedState.getMessageId(), savedState.getVersion(), draft.state(), savedState.getUpdatedAt()));
        }

        if (phase2.statePatch() != null) {
            UUID targetUiMsgId = phase1.latestSnapshot().messageId();
            ChatState latestState = chatStateRepository.findById(targetUiMsgId)
                    .orElseThrow(ResourceNotFoundException::chatState);
            JsonNode currentState = parseJson(latestState.getStateJson());
            JsonNode mergedState = uiPatcher.applyStateMergePatch(currentState, phase2.statePatch());

            latestState.replaceState(serializeJson(mergedState), Instant.now());
            ChatState savedState = chatStateRepository.saveAndFlush(latestState);

            return new SendMessageResponse(
                    toMessageResponse(phase1.userMessage(), false),
                    toMessageResponse(aiMessage, false),
                    null,
                    new StateResponse(savedState.getMessageId(), savedState.getVersion(), mergedState, savedState.getUpdatedAt()));
        }

        return new SendMessageResponse(
                toMessageResponse(phase1.userMessage(), false),
                toMessageResponse(aiMessage, false),
                null,
                null);
    }

    private UiDraft materializeUiDraft(DecodedUiBlock block, UiSnapshot base) {
        if (block.mode() == UiMode.PATCH && base == null) {
            throw new CodecException("Phiên chưa có giao diện nào, hãy dùng m: c để tạo mới");
        }
        JsonNode finalUi = block.mode() == UiMode.CREATE
                ? block.ui()
                : uiPatcher.applyUiOps(base.ui(), block.ops());
        uiValidator.validateUi(finalUi);

        JsonNode finalState;
        if (block.mode() == UiMode.CREATE) {
            finalState = block.statePart() != null ? block.statePart() : jsonMapper.createObjectNode();
            uiValidator.validateStateObject(finalState);
        } else {
            JsonNode baseState = base.state();
            finalState = block.statePart() != null
                    ? uiPatcher.applyStateMergePatch(baseState, block.statePart())
                    : baseState;
        }
        return new UiDraft(finalUi, finalState);
    }

    private UiSnapshot loadLatestSnapshot(UUID sessionId) {
        List<ChatUi> latestList = chatUiRepository.findLatestBySessionId(sessionId, PageRequest.of(0, 1));
        if (latestList.isEmpty()) {
            return null;
        }
        ChatUi ui = latestList.getFirst();
        ChatState state = chatStateRepository.findById(ui.getMessageId()).orElse(null);
        JsonNode uiNode = parseJson(ui.getUiJson());
        JsonNode stateNode = state != null ? parseJson(state.getStateJson()) : jsonMapper.createObjectNode();
        return new UiSnapshot(ui.getMessageId(), uiNode, stateNode);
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
        return new RouteCommand(ChatRoute.NORMAL, content);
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

    private JsonNode parseJson(String raw) {
        try {
            return jsonMapper.readTree(raw);
        } catch (JacksonException ex) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private String serializeJson(JsonNode node) {
        try {
            return jsonMapper.writeValueAsString(node);
        } catch (JacksonException ex) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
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

    private static SessionResponse toSessionResponse(ChatSession session) {
        return new SessionResponse(session.getId(), session.getTitle(), session.getCreatedAt());
    }

    private static MessageResponse toMessageResponse(ChatMessage message, boolean hasUi) {
        return new MessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getRole(),
                message.getContent(),
                message.getCreatedAt(),
                hasUi);
    }

    private enum ChatRoute {
        NORMAL,
        EDIT_UI,
        EDIT_STATE
    }

    private record RouteCommand(ChatRoute route, String instruction) {
    }

    private record UiSnapshot(UUID messageId, JsonNode ui, JsonNode state) {
    }

    private record UiDraft(JsonNode ui, JsonNode state) {
    }

    private record Phase1Result(
            ChatMessage userMessage,
            List<ChatMessage> chronologicalHistory,
            UiSnapshot latestSnapshot) {
    }

    private record Phase2Result(String prose, DecodedUiBlock uiBlock, ObjectNode statePatch) {
        private static Phase2Result textOnly(String prose) {
            return new Phase2Result(prose, null, null);
        }

        private static Phase2Result forUi(String prose, DecodedUiBlock uiBlock) {
            return new Phase2Result(prose, uiBlock, null);
        }

        private static Phase2Result forState(String prose, ObjectNode statePatch) {
            return new Phase2Result(prose, null, statePatch);
        }
    }
}
