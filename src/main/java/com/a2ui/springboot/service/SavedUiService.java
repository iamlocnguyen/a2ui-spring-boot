package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.SavedUiResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatUi;
import com.a2ui.springboot.entity.MessageRole;
import com.a2ui.springboot.entity.SavedUiPrompt;
import com.a2ui.springboot.entity.SavedUiTemplate;
import com.a2ui.springboot.exception.AppException;
import com.a2ui.springboot.exception.ErrorCode;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.exception.ResourceNotFoundException;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.ChatUiRepository;
import com.a2ui.springboot.repository.SavedUiPromptRepository;
import com.a2ui.springboot.repository.SavedUiTemplateRepository;
import com.a2ui.springboot.service.A2uiYamlCodec.CodecException;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedSaveUiBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.DecodedUiBlock;
import com.a2ui.springboot.service.A2uiYamlCodec.SplitReply;
import com.a2ui.springboot.service.LlmClient.LlmReply;
import com.a2ui.springboot.service.UserDbService.QueryResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Manages saving variable-bound UI templates via Gemini prompt-variation generalization and
 * replaying matching saved templates directly from indexed prompt rows with live database queries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SavedUiService {

    private static final int MAX_NORMALIZED_PROMPT_LENGTH = 500;
    private static final String ACTION_LABEL_PREFIX = "▶ ";
    private static final String DEFAULT_ROWS_BIND_KEY = "rows";

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final ChatUiRepository chatUiRepository;
    private final SavedUiTemplateRepository savedUiTemplateRepository;
    private final SavedUiPromptRepository savedUiPromptRepository;
    private final LlmClient llmClient;
    private final A2uiYamlCodec yamlCodec;
    private final UserDbService userDbService;
    private final UiValidator uiValidator;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate transactionTemplate;

    /**
     * Replayed template ready for Phase 3 persistence without invoking Gemini.
     *
     * @param prose concise Vietnamese status message
     * @param uiBlock canonical UI block paired with freshly hydrated state
     * @param sourceDbKey optional source DB key copied onto the new {@code chat_ui} row
     * @param sourceSql optional source {@code SELECT} SQL copied onto the new {@code chat_ui} row
     * @param sourceBindKey optional state bind key copied onto the new {@code chat_ui} row
     */
    public record ReplayedTemplate(
            String prose,
            DecodedUiBlock uiBlock,
            String sourceDbKey,
            String sourceSql,
            String sourceBindKey) {
    }

    private record PreparedSave(
            String originalPrompt,
            String canonicalNorm,
            String rawUiJson,
            JsonNode originalUiNode,
            String compactUiYaml,
            String dbKey,
            String sql,
            String bindKey) {
    }

    /**
     * Saves a reusable UI template in 3 non-blocking phases:
     * (1) read and validate ownership/source UI in a short transaction,
     * (2) call Gemini once outside any transaction to generate corresponding prompt variations and
     *     verify/normalize the variable-bound UI tree,
     * (3) persist {@code saved_ui_templates} and {@code saved_ui_prompts} atomically.
     *
     * @param sessionId owning chat session identifier
     * @param messageId target AI message identifier owning the {@code chat_ui}
     * @return saved template summary including all generated prompt triggers
     */
    public SavedUiResponse saveFromMessage(UUID sessionId, UUID messageId) {
        if (sessionId == null || !sessionRepository.existsById(sessionId)) {
            throw ResourceNotFoundException.chatSession();
        }
        if (messageId == null) {
            throw ResourceNotFoundException.chatMessage();
        }
        llmClient.requireConfigured();

        PreparedSave prepared = prepareSavePhase1(sessionId, messageId);
        DecodedSaveUiBlock generated = generateSaveBundlePhase2(sessionId, prepared);
        String finalUiJson = chooseFinalUiJson(prepared, generated.ui());
        Map<String, String> promptMap = buildNormalizedPromptMap(prepared, generated.prompts());

        return commitSavePhase3(messageId, prepared, finalUiJson, promptMap);
    }

    /**
     * Checks whether a user prompt matches any saved trigger in {@code saved_ui_prompts} (or legacy
     * {@code saved_ui_templates}) and hydrates a fresh {@code chat_state} from the live database
     * without calling Gemini.
     *
     * @param rawPrompt user message text
     * @return {@link ReplayedTemplate} if matched, or {@link Optional#empty()} to proceed to Gemini
     */
    public Optional<ReplayedTemplate> tryReplayMatch(String rawPrompt) {
        String normalized = normalizePrompt(stripEditUiPrefix(rawPrompt));
        if (normalized.isEmpty() || normalized.length() > MAX_NORMALIZED_PROMPT_LENGTH) {
            return Optional.empty();
        }

        Optional<SavedUiTemplate> found = savedUiPromptRepository.findByNormalizedPrompt(normalized)
                .flatMap(entry -> savedUiTemplateRepository.findById(entry.getTemplateId()))
                .or(() -> savedUiTemplateRepository.findByNormalizedPrompt(normalized));
        if (found.isEmpty()) {
            return Optional.empty();
        }

        SavedUiTemplate template = found.get();
        ObjectNode uiNode = parseUiJson(template.getUiJson());
        uiValidator.validateUi(uiNode);

        ObjectNode freshState = jsonMapper.createObjectNode();
        String prose;
        if (template.getSourceDbKey() != null && template.getSourceSql() != null) {
            try {
                QueryResult res = userDbService.executeSelect(
                        template.getSourceDbKey(), template.getSourceSql());
                String bindKey = (template.getSourceBindKey() != null && !template.getSourceBindKey().isBlank())
                        ? template.getSourceBindKey()
                        : DEFAULT_ROWS_BIND_KEY;
                freshState.set(bindKey, jsonMapper.valueToTree(res.rows()));
                freshState.put("rowCount", res.rowCount());
                prose = "Đã mở lại giao diện đã lưu với dữ liệu mới nhất (" + res.rowCount() + " dòng).";
            } catch (InvalidInputException | DataAccessException ex) {
                log.warn("Saved template live query failed templateId={}: {}", template.getId(), ex.getMessage());
                return Optional.empty();
            }
        } else {
            prose = "Đã mở lại giao diện đã lưu.";
        }

        log.info("Replayed saved UI template id={} hasLiveQuery={}",
                template.getId(), template.getSourceSql() != null);
        return Optional.of(new ReplayedTemplate(
                prose,
                new DecodedUiBlock(uiNode, true, freshState),
                template.getSourceDbKey(),
                template.getSourceSql(),
                template.getSourceBindKey()));
    }

    /**
     * Detects the top-level array state key bound to the first {@code list} component inside
     * {@code uiJson}, falling back to {@code "rows"} when present in {@code stateJson}.
     *
     * @param uiJson canonical flat {@code chat_ui} JSON
     * @param stateJson optional {@code chat_state} JSON
     * @return detected bind key if found
     */
    public static Optional<String> resolveDataBindKey(JsonNode uiJson, JsonNode stateJson) {
        Optional<String> fromList = detectArrayBindKey(uiJson);
        if (fromList.isPresent()) {
            return fromList;
        }
        if (stateJson != null && stateJson.isObject()) {
            if (stateJson.has(DEFAULT_ROWS_BIND_KEY) && stateJson.get(DEFAULT_ROWS_BIND_KEY).isArray()) {
                return Optional.of(DEFAULT_ROWS_BIND_KEY);
            }
            for (Map.Entry<String, JsonNode> entry : stateJson.properties()) {
                if (entry.getValue() != null && entry.getValue().isArray()) {
                    return Optional.of(entry.getKey());
                }
            }
        }
        return Optional.empty();
    }

    private PreparedSave prepareSavePhase1(UUID sessionId, UUID messageId) {
        PreparedSave prepared = transactionTemplate.execute(status -> {
            ChatMessage aiMsg = messageRepository.findById(messageId)
                    .orElseThrow(ResourceNotFoundException::chatMessage);
            if (!sessionId.equals(aiMsg.getSessionId())) {
                throw ResourceNotFoundException.chatMessage();
            }
            if (aiMsg.getRole() != MessageRole.AI) {
                throw new InvalidInputException("Chỉ tin nhắn AI có giao diện mới có thể lưu mẫu");
            }

            ChatUi chatUi = chatUiRepository.findById(messageId)
                    .orElseThrow(ResourceNotFoundException::chatUi);
            JsonNode uiNode = parseUiJson(chatUi.getUiJson());
            uiValidator.validateUi(uiNode);
            userDbService.validateDeclaredDbActionsInUi(uiNode);

            String originalPrompt = findOriginatingPrompt(sessionId, messageId);
            String canonicalNorm = normalizePrompt(originalPrompt);
            if (canonicalNorm.isEmpty()) {
                throw new InvalidInputException("Không tìm thấy câu lệnh hợp lệ để gắn với giao diện này");
            }
            if (canonicalNorm.length() > MAX_NORMALIZED_PROMPT_LENGTH) {
                throw new InvalidInputException(
                        "Câu lệnh gốc quá dài để lưu mẫu giao diện (tối đa " + MAX_NORMALIZED_PROMPT_LENGTH + " ký tự)");
            }

            String dbKey = chatUi.getSourceDbKey();
            String sql = chatUi.getSourceSql();
            String bindKey = chatUi.getSourceBindKey();
            if (dbKey != null && sql != null) {
                dbKey = userDbService.requireValidDbKey(dbKey);
                sql = userDbService.requireCleanSql(sql);
                if (bindKey == null || bindKey.isBlank()) {
                    bindKey = detectArrayBindKey(uiNode).orElse(DEFAULT_ROWS_BIND_KEY);
                }
            } else {
                dbKey = null;
                sql = null;
                bindKey = null;
            }

            String compactUiYaml = yamlCodec.encodeSnapshot(uiNode, null);
            return new PreparedSave(
                    originalPrompt,
                    canonicalNorm,
                    chatUi.getUiJson(),
                    uiNode,
                    compactUiYaml,
                    dbKey,
                    sql,
                    bindKey);
        });
        if (prepared == null) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
        return prepared;
    }

    private DecodedSaveUiBlock generateSaveBundlePhase2(UUID sessionId, PreparedSave prepared) {
        LlmReply reply = llmClient.completeSaveUiTemplate(
                sessionId, prepared.originalPrompt(), prepared.compactUiYaml(), prepared.sql());
        try {
            SplitReply split = yamlCodec.splitReply(reply.text(), reply.truncated(), "");
            String yamlBody = split.yamlContent();
            if (yamlBody == null) {
                String stripped = reply.text().strip();
                if (stripped.startsWith("prompts:")) {
                    yamlBody = stripped;
                } else {
                    throw new CodecException("Gemini không trả về khối YAML hợp lệ khi lưu giao diện");
                }
            }
            return yamlCodec.decodeSaveUiBlock(yamlBody);
        } catch (CodecException ex) {
            log.warn("Gemini save-UI YAML parse failed sessionId={}: {}", sessionId, ex.getMessage());
            throw new AppException(ErrorCode.LLM_BAD_RESPONSE);
        }
    }

    private String chooseFinalUiJson(PreparedSave prepared, ObjectNode candidateUi) {
        if (candidateUi == null) {
            return prepared.rawUiJson();
        }
        try {
            uiValidator.validateUi(candidateUi);
            userDbService.validateDeclaredDbActionsInUi(candidateUi);
            if (countDeclaredDbActions(candidateUi) < countDeclaredDbActions(prepared.originalUiNode())) {
                log.warn("Gemini save-UI dropped action.db declarations; keeping original validated UI");
                return prepared.rawUiJson();
            }
            return jsonMapper.writeValueAsString(candidateUi);
        } catch (InvalidInputException | JacksonException ex) {
            log.warn("Gemini normalized UI failed validation ({}); falling back to original UI", ex.getMessage());
            return prepared.rawUiJson();
        }
    }

    private SavedUiResponse commitSavePhase3(
            UUID messageId,
            PreparedSave prepared,
            String finalUiJson,
            Map<String, String> promptMap) {
        SavedUiResponse saved = transactionTemplate.execute(status -> {
            Instant now = Instant.now();
            SavedUiTemplate existing = savedUiTemplateRepository
                    .findByNormalizedPrompt(prepared.canonicalNorm())
                    .orElse(null);
            SavedUiTemplate persisted;
            if (existing != null) {
                existing.updateTemplate(
                        prepared.originalPrompt(),
                        finalUiJson,
                        prepared.dbKey(),
                        prepared.sql(),
                        prepared.bindKey(),
                        now);
                persisted = savedUiTemplateRepository.saveAndFlush(existing);
            } else {
                persisted = savedUiTemplateRepository.saveAndFlush(new SavedUiTemplate(
                        UUID.randomUUID(),
                        prepared.canonicalNorm(),
                        prepared.originalPrompt(),
                        finalUiJson,
                        prepared.dbKey(),
                        prepared.sql(),
                        prepared.bindKey(),
                        now));
            }

            savedUiPromptRepository.deleteByTemplateId(persisted.getId());
            savedUiPromptRepository.deleteByNormalizedPromptIn(promptMap.keySet());
            savedUiPromptRepository.flush();

            List<SavedUiPrompt> promptEntities = new ArrayList<>(promptMap.size());
            for (Map.Entry<String, String> entry : promptMap.entrySet()) {
                promptEntities.add(new SavedUiPrompt(
                        UUID.randomUUID(),
                        persisted.getId(),
                        entry.getKey(),
                        entry.getValue()));
            }
            savedUiPromptRepository.saveAllAndFlush(promptEntities);

            List<String> promptTexts = List.copyOf(promptMap.values());
            log.info("Saved reusable UI template id={} messageId={} hasLiveQuery={} promptCount={}",
                    persisted.getId(), messageId, persisted.getSourceSql() != null, promptTexts.size());
            return new SavedUiResponse(
                    persisted.getId(),
                    messageId,
                    persisted.getOriginalPrompt(),
                    persisted.getNormalizedPrompt(),
                    promptTexts,
                    persisted.getSourceSql() != null,
                    persisted.getUpdatedAt());
        });
        if (saved == null) {
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
        return saved;
    }

    private static Map<String, String> buildNormalizedPromptMap(
            PreparedSave prepared, List<String> generatedPrompts) {
        Map<String, String> promptMap = new LinkedHashMap<>();
        promptMap.put(prepared.canonicalNorm(), clampPromptText(prepared.originalPrompt()));
        for (String candidate : generatedPrompts) {
            String norm = normalizePrompt(candidate);
            if (!norm.isEmpty() && norm.length() <= MAX_NORMALIZED_PROMPT_LENGTH) {
                promptMap.putIfAbsent(norm, clampPromptText(candidate));
            }
        }
        return promptMap;
    }

    private static String clampPromptText(String text) {
        String trimmed = text.trim();
        return trimmed.length() <= MAX_NORMALIZED_PROMPT_LENGTH
                ? trimmed
                : trimmed.substring(0, MAX_NORMALIZED_PROMPT_LENGTH);
    }

    private static int countDeclaredDbActions(JsonNode ui) {
        JsonNode nodes = ui != null ? ui.get("nodes") : null;
        if (nodes == null || !nodes.isObject()) {
            return 0;
        }
        int count = 0;
        for (Map.Entry<String, JsonNode> entry : nodes.properties()) {
            JsonNode action = entry.getValue() != null ? entry.getValue().get("action") : null;
            if (action != null && action.isObject() && action.has("db")) {
                count++;
            }
        }
        return count;
    }

    private static Optional<String> detectArrayBindKey(JsonNode uiJson) {
        if (uiJson == null || !uiJson.isObject()) {
            return Optional.empty();
        }
        JsonNode nodes = uiJson.get("nodes");
        if (nodes == null || !nodes.isObject()) {
            return Optional.empty();
        }
        for (Map.Entry<String, JsonNode> entry : nodes.properties()) {
            JsonNode node = entry.getValue();
            if (node != null && "list".equals(node.path("type").asString(""))) {
                JsonNode bind = node.get("bind");
                if (bind != null && bind.isString() && !bind.asString().isBlank()) {
                    return Optional.of(bind.asString().trim());
                }
            }
        }
        return Optional.empty();
    }

    private String findOriginatingPrompt(UUID sessionId, UUID aiMessageId) {
        List<ChatMessage> history = messageRepository.findBySessionIdOrderByCreatedAtAscIdAsc(sessionId);
        int targetIdx = -1;
        for (int i = 0; i < history.size(); i++) {
            if (aiMessageId.equals(history.get(i).getId())) {
                targetIdx = i;
                break;
            }
        }
        if (targetIdx <= 0) {
            throw new InvalidInputException("Không tìm thấy tin nhắn người dùng gốc để lưu giao diện");
        }

        ChatMessage fallbackUser = null;
        for (int i = targetIdx - 1; i >= 0; i--) {
            ChatMessage candidate = history.get(i);
            if (candidate.getRole() != MessageRole.USER) {
                continue;
            }
            if (fallbackUser == null) {
                fallbackUser = candidate;
            }
            String content = candidate.getContent() == null ? "" : candidate.getContent();
            if (!content.startsWith(ACTION_LABEL_PREFIX)) {
                return stripEditUiPrefix(content);
            }
        }
        if (fallbackUser != null) {
            return stripEditUiPrefix(fallbackUser.getContent());
        }
        throw new InvalidInputException("Không tìm thấy tin nhắn người dùng gốc để lưu giao diện");
    }

    private ObjectNode parseUiJson(String rawUiJson) {
        try {
            JsonNode node = jsonMapper.readTree(rawUiJson);
            if (node instanceof ObjectNode obj) {
                return obj;
            }
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        } catch (JacksonException ex) {
            log.error("Corrupted JSON stored in saved_ui_templates");
            throw new AppException(ErrorCode.INTERNAL_ERROR);
        }
    }

    private static String stripEditUiPrefix(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 8 && trimmed.substring(0, 8).equalsIgnoreCase("/edit-ui")
                && Character.isWhitespace(trimmed.charAt(8))) {
            return trimmed.substring(8).trim();
        }
        return trimmed;
    }

    /**
     * Normalizes a prompt by trimming, collapsing internal whitespace to single spaces, and
     * lowercasing with {@link Locale#ROOT}.
     *
     * @param rawPrompt user prompt string
     * @return normalized lookup key
     */
    public static String normalizePrompt(String rawPrompt) {
        if (rawPrompt == null) {
            return "";
        }
        return rawPrompt.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
