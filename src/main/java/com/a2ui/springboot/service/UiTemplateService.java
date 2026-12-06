package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.SaveUiTemplateRequest;
import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.dto.TemplateActionRequest;
import com.a2ui.springboot.dto.TemplateActionResponse;
import com.a2ui.springboot.dto.UiTemplateSummaryResponse;
import com.a2ui.springboot.dto.UiTemplateViewResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.SqlQueryRecord;
import com.a2ui.springboot.entity.SqlWriteActionRecord;
import com.a2ui.springboot.entity.TemplateSqlQueryRecord;
import com.a2ui.springboot.entity.TemplateSqlWriteActionRecord;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.entity.UiTemplateRecord;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.SqlWriteActionRecordRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.repository.UiTemplateRepository;
import com.a2ui.springboot.service.A2uiPatchEngine.AppliedPatchResult;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import com.a2ui.springboot.service.SqlExecutionService.WriteResult;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Manages saved reusable A2UI templates, live SQL hydration for Form View, and server-side template actions.
 */
@Service
public class UiTemplateService {

    public static final int MAX_TEMPLATES_PER_DB = 50;
    public static final int MAX_NAME_LENGTH = 80;

    private static final Pattern CONTROL_OR_FORMAT_RE = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern WHITESPACE_RE = Pattern.compile("\\s+");
    private static final Pattern REFRESH_KEY_RE = Pattern.compile("^sql_refresh_(q[1-9]\\d?)$");
    private static final Pattern WRITE_KEY_RE = Pattern.compile("^sql_write_(w[1-9]\\d?)$");

    public record SaveResult(UiTemplateSummaryResponse template, boolean created) {
    }

    private final UiTemplateRepository templateRepository;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final SqlQueryRecordRepository sqlQueryRecordRepository;
    private final SqlWriteActionRecordRepository sqlWriteActionRecordRepository;
    private final A2uiValidator validator;
    private final A2uiPatchEngine patchEngine;
    private final SqlExecutionService sqlExecutionService;
    private final SqlViewAssembler sqlViewAssembler;
    private final UserDatabaseRegistry userDatabaseRegistry;
    private final SchemaIntrospectionService schemaIntrospectionService;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Autowired
    public UiTemplateService(
            UiTemplateRepository templateRepository,
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SqlWriteActionRecordRepository sqlWriteActionRecordRepository,
            A2uiValidator validator,
            A2uiPatchEngine patchEngine,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            @Autowired(required = false) UserDatabaseRegistry userDatabaseRegistry,
            @Autowired(required = false) SchemaIntrospectionService schemaIntrospectionService,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.templateRepository = templateRepository;
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.sqlQueryRecordRepository = sqlQueryRecordRepository;
        this.sqlWriteActionRecordRepository = sqlWriteActionRecordRepository;
        this.validator = validator;
        this.patchEngine = patchEngine;
        this.sqlExecutionService = sqlExecutionService;
        this.sqlViewAssembler = sqlViewAssembler;
        this.userDatabaseRegistry = userDatabaseRegistry;
        this.schemaIntrospectionService = schemaIntrospectionService;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public SaveResult saveFromSession(
            UUID sessionId,
            SaveUiTemplateRequest request,
            String rawIdempotencyKey
    ) {
        String idempotencyKey = null;
        if (rawIdempotencyKey != null && !rawIdempotencyKey.isBlank()) {
            idempotencyKey = UiGenerationService.validateIdempotencyKey(rawIdempotencyKey);
            Optional<UiTemplateRecord> replay = templateRepository.findByClientRequestId(idempotencyKey);
            if (replay.isPresent()) {
                return new SaveResult(toSummary(replay.get()), false);
            }
        }

        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        String dbKey = resolveValidDbKey(session.getDbKey());

        ChatMessage targetMessage = resolveTargetUiMessage(sessionId, request != null ? request.messageId() : null);

        Optional<UiSurface> surfaceOpt = surfaceRepository != null
                ? surfaceRepository.findById(targetMessage.getId())
                : Optional.empty();

        String canonicalDocJson;
        long sourceRevision;
        if (surfaceOpt.isPresent()) {
            canonicalDocJson = surfaceOpt.get().getDocument();
            sourceRevision = surfaceOpt.get().getRevision();
        } else {
            canonicalDocJson = validator.validateAndCanonicalize(objectMapper.readTree(targetMessage.getPayload()));
            sourceRevision = 0L;
        }

        // Validate document integrity before saving
        validator.validateAndCanonicalize(objectMapper.readTree(canonicalDocJson));

        List<SqlQueryRecord> sourceQueries = sqlQueryRecordRepository != null
                ? sqlQueryRecordRepository.findAllBySurfaceMessageIdAndSessionId(targetMessage.getId(), sessionId)
                : List.of();
        List<SqlWriteActionRecord> sourceWrites = sqlWriteActionRecordRepository != null
                ? sqlWriteActionRecordRepository.findAllBySurfaceMessageIdAndSessionId(targetMessage.getId(), sessionId)
                : List.of();

        for (SqlQueryRecord q : sourceQueries) {
            if (!dbKey.equals(q.dbKey())) {
                throw new DatabaseMismatchException(q.dbKey(), dbKey);
            }
        }
        for (SqlWriteActionRecord w : sourceWrites) {
            if (!dbKey.equals(w.dbKey())) {
                throw new DatabaseMismatchException(w.dbKey(), dbKey);
            }
        }

        if (templateRepository.countByDbKey(dbKey) >= MAX_TEMPLATES_PER_DB) {
            throw new InvalidTemplateException(
                    "Maximum number of saved templates (" + MAX_TEMPLATES_PER_DB + ") reached for database '" + dbKey + "'"
            );
        }

        String rawRequestedName = request != null ? request.name() : null;
        String finalName;
        String nameNormalized;
        if (rawRequestedName != null && !rawRequestedName.isBlank()) {
            finalName = sanitizeName(rawRequestedName);
            nameNormalized = normalizeName(finalName);
            if (templateRepository.existsByDbKeyAndNameNormalized(dbKey, nameNormalized)) {
                throw new TemplateNameConflictException(
                        "A saved template named '" + finalName + "' already exists for this database"
                );
            }
        } else {
            String baseName = extractAutoName(canonicalDocJson, targetMessage.getContent());
            finalName = resolveUniqueAutoName(dbKey, baseName);
            nameNormalized = normalizeName(finalName);
        }

        boolean shouldPin = request == null || request.pin() == null || request.pin();
        Instant now = clock.instant();
        UUID templateId = UUID.randomUUID();

        UiTemplateRecord record = new UiTemplateRecord(
                templateId,
                dbKey,
                finalName,
                nameNormalized,
                canonicalDocJson,
                "{}",
                shouldPin,
                sessionId,
                targetMessage.getId(),
                sourceRevision,
                idempotencyKey,
                now,
                now
        );

        List<TemplateSqlQueryRecord> templateQueries = sourceQueries.stream()
                .map(q -> new TemplateSqlQueryRecord(templateId, q.queryKey(), dbKey, q.sqlText(), q.title()))
                .toList();
        List<TemplateSqlWriteActionRecord> templateWrites = sourceWrites.stream()
                .map(w -> new TemplateSqlWriteActionRecord(templateId, w.actionKey(), dbKey, w.sqlText(), w.paramNames()))
                .toList();

        templateRepository.insert(record, templateQueries, templateWrites);
        return new SaveResult(toSummary(record), true);
    }

    public List<UiTemplateSummaryResponse> list(String requestedDbKey) {
        String dbKey = resolveValidDbKey(requestedDbKey);
        return templateRepository.findByDbKey(dbKey).stream()
                .map(this::toSummary)
                .toList();
    }

    public UiTemplateViewResponse getPinnedView(String requestedDbKey) {
        String dbKey = resolveValidDbKey(requestedDbKey);
        UiTemplateRecord record = templateRepository.findPinnedByDbKey(dbKey)
                .orElseThrow(() -> new UiTemplateNotFoundException("No pinned template for database: " + dbKey));
        return buildLiveView(record);
    }

    public UiTemplateViewResponse getView(UUID templateId, String requestedDbKey) {
        UiTemplateRecord record = templateRepository.findById(templateId)
                .orElseThrow(() -> new UiTemplateNotFoundException(templateId));
        assertDbMatch(record, requestedDbKey);
        return buildLiveView(record);
    }

    public TemplateActionResponse executeAction(
            UUID templateId,
            TemplateActionRequest request,
            String requestedDbKey
    ) {
        UiTemplateRecord record = templateRepository.findById(templateId)
                .orElseThrow(() -> new UiTemplateNotFoundException(templateId));
        assertDbMatch(record, requestedDbKey);

        A2uiValidator.SurfaceMetadata metadata = parseMetadataJson(record.canonicalDocumentJson());
        A2uiValidator.ButtonSpec button = metadata.buttons().get(request.buttonId());
        if (button == null) {
            throw new InvalidUiActionException("Unknown buttonId: " + request.buttonId());
        }

        Map<String, Object> sanitizedValues = validateValues(request.values(), metadata.inputFields());
        String actionName = button.action();

        if (SqlViewAssembler.REFRESH_ACTION.equals(actionName) || REFRESH_KEY_RE.matcher(actionName).matches()) {
            UiTemplateViewResponse refreshed = buildLiveView(record);
            return new TemplateActionResponse(
                    record.id(),
                    "Đã làm mới dữ liệu",
                    refreshed.uiPayload(),
                    refreshed.state(),
                    refreshed.queryErrors()
            );
        }

        Matcher writeMatcher = WRITE_KEY_RE.matcher(actionName);
        if (writeMatcher.matches()) {
            String actionKey = writeMatcher.group(1);
            List<TemplateSqlWriteActionRecord> writes = templateRepository.findWritesByTemplateId(record.id());
            TemplateSqlWriteActionRecord writeRec = writes.stream()
                    .filter(w -> actionKey.equals(w.actionKey()))
                    .findFirst()
                    .orElseThrow(() -> new InvalidUiActionException("Write action not found on template: " + actionKey));

            if (sqlExecutionService == null) {
                throw new InvalidUiActionException("SQL execution service is unavailable");
            }
            UserDatabaseRegistry.UserDatabase targetDb = userDatabaseRegistry != null
                    ? userDatabaseRegistry.require(record.dbKey())
                    : null;
            SchemaSnapshot schema = schemaIntrospectionService != null
                    ? schemaIntrospectionService.getSnapshot(record.dbKey())
                    : null;
            WriteResult writeResult = sqlExecutionService.executeWrite(
                    writeRec.sqlText(),
                    sanitizedValues,
                    schema,
                    targetDb
            );

            UiTemplateViewResponse refreshed = buildLiveView(record);
            String summary = "Đã cập nhật " + writeResult.affectedRows() + " dòng (" + writeResult.elapsedMs() + "ms)";
            return new TemplateActionResponse(
                    record.id(),
                    summary,
                    refreshed.uiPayload(),
                    refreshed.state(),
                    refreshed.queryErrors()
            );
        }

        UiTemplateViewResponse current = buildLiveView(record);
        String summary = sanitizedValues.isEmpty()
                ? "Đã thực hiện: " + actionName
                : "Đã gửi: " + actionName + " (" + sanitizedValues.size() + " trường)";
        return new TemplateActionResponse(
                record.id(),
                summary,
                current.uiPayload(),
                sanitizedValues,
                current.queryErrors()
        );
    }

    @Transactional
    public UiTemplateSummaryResponse pin(UUID templateId) {
        UiTemplateRecord record = templateRepository.findById(templateId)
                .orElseThrow(() -> new UiTemplateNotFoundException(templateId));
        Instant now = clock.instant();
        templateRepository.unpinAllForDb(record.dbKey(), now);
        templateRepository.setPinned(record.id(), true, now);
        UiTemplateRecord updated = templateRepository.findById(templateId).orElse(record);
        return toSummary(updated);
    }

    @Transactional
    public void unpin(UUID templateId) {
        UiTemplateRecord record = templateRepository.findById(templateId)
                .orElseThrow(() -> new UiTemplateNotFoundException(templateId));
        templateRepository.setPinned(record.id(), false, clock.instant());
    }

    @Transactional
    public void delete(UUID templateId) {
        int deleted = templateRepository.deleteById(templateId);
        if (deleted == 0) {
            throw new UiTemplateNotFoundException(templateId);
        }
    }

    public static String sanitizeName(String raw) {
        if (raw == null) {
            throw new InvalidTemplateException("Template name must not be null");
        }
        if (raw.indexOf('\u0000') >= 0) {
            throw new InvalidTemplateException("Template name must not contain null characters");
        }
        String nfc = Normalizer.normalize(raw, Normalizer.Form.NFC);
        String spaced = WHITESPACE_RE.matcher(nfc).replaceAll(" ");
        String stripped = CONTROL_OR_FORMAT_RE.matcher(spaced).replaceAll("");
        String collapsed = WHITESPACE_RE.matcher(stripped).replaceAll(" ").trim();
        if (collapsed.isEmpty()) {
            throw new InvalidTemplateException("Template name must not be blank");
        }
        int cpCount = collapsed.codePointCount(0, collapsed.length());
        if (cpCount > MAX_NAME_LENGTH) {
            throw new InvalidTemplateException("Template name exceeds maximum length of " + MAX_NAME_LENGTH);
        }
        return collapsed;
    }

    public static String normalizeName(String sanitized) {
        return sanitized.toLowerCase(Locale.ROOT);
    }

    private UiTemplateViewResponse buildLiveView(UiTemplateRecord record) {
        String currentCanonical = record.canonicalDocumentJson();
        List<String> queryErrors = new ArrayList<>();

        List<TemplateSqlQueryRecord> queries = templateRepository.findQueriesByTemplateId(record.id());
        if (!queries.isEmpty() && sqlExecutionService != null && sqlViewAssembler != null && patchEngine != null) {
            UserDatabaseRegistry.UserDatabase targetDb = userDatabaseRegistry != null
                    ? userDatabaseRegistry.require(record.dbKey())
                    : null;
            for (TemplateSqlQueryRecord q : queries) {
                try {
                    String safeSql = SqlReadOnlyGuard.validateReadOnlySelect(q.sqlText());
                    SqlResultSet rs = sqlExecutionService.executeReadOnly(safeSql, targetDb);
                    List<String> tableIds = findBoundTableIds(currentCanonical, q.queryKey());
                    String metaId = findMetaBadgeId(currentCanonical, q.queryKey());
                    if (!tableIds.isEmpty() || metaId != null) {
                        List<ObjectNode> ops = sqlViewAssembler.buildRefreshUiPatch(rs, tableIds, metaId);
                        if (!ops.isEmpty()) {
                            ObjectNode patchRoot = objectMapper.createObjectNode();
                            ArrayNode uiPatchArr = objectMapper.createArrayNode();
                            for (ObjectNode op : ops) {
                                uiPatchArr.add(op);
                            }
                            patchRoot.set("uiPatch", uiPatchArr);
                            AppliedPatchResult patched = patchEngine.applyServerPatch(
                                    currentCanonical,
                                    "{}",
                                    patchRoot,
                                    Set.of()
                            );
                            currentCanonical = patched.nextCanonicalDocJson();
                        }
                    }
                } catch (SqlTimeoutException ex) {
                    queryErrors.add("Truy vấn " + q.queryKey() + " vượt quá thời gian chờ.");
                } catch (Exception ex) {
                    queryErrors.add("Không thể tải dữ liệu cho " + q.queryKey() + " (schema hoặc DB đã thay đổi).");
                }
            }
        }

        String compactJson = validator.validateAndCompact(objectMapper.readTree(currentCanonical));
        JsonNode compactNode = objectMapper.readTree(compactJson);
        Map<String, Object> state = parseStateMap(record.initialStateJson());
        return new UiTemplateViewResponse(
                record.id(),
                record.dbKey(),
                record.name(),
                record.pinned(),
                compactNode,
                state,
                List.copyOf(queryErrors),
                record.updatedAt()
        );
    }

    private ChatMessage resolveTargetUiMessage(UUID sessionId, UUID messageId) {
        if (messageId != null) {
            ChatMessage msg = messageRepository.findById(messageId)
                    .filter(m -> sessionId.equals(m.getSessionId()))
                    .orElseThrow(() -> new UiMessageNotFoundException("Message not found in session"));
            if (msg.getKind() != ChatMessageKind.UI) {
                throw new InvalidTemplateException("Selected message is not a UI surface");
            }
            return msg;
        }
        List<ChatMessage> all = messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(sessionId);
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).getKind() == ChatMessageKind.UI) {
                return all.get(i);
            }
        }
        throw new NoUiSurfaceException("Session does not contain any UI surface to save");
    }

    private String resolveValidDbKey(String requestedDbKey) {
        if (userDatabaseRegistry != null) {
            return userDatabaseRegistry.resolveOrDefault(requestedDbKey).key();
        }
        return (requestedDbKey == null || requestedDbKey.isBlank()) ? "dev" : requestedDbKey.strip();
    }

    private void assertDbMatch(UiTemplateRecord record, String requestedDbKey) {
        if (requestedDbKey == null || requestedDbKey.isBlank()) {
            return;
        }
        String resolved = resolveValidDbKey(requestedDbKey);
        if (!record.dbKey().equals(resolved)) {
            throw new DatabaseMismatchException(record.dbKey(), resolved);
        }
    }

    private String extractAutoName(String canonicalDocJson, String fallbackContent) {
        try {
            JsonNode tree = objectMapper.readTree(canonicalDocJson);
            String title = findFirstTitleText(tree.get("root"));
            if (title != null && !title.isBlank()) {
                return truncateCodePoints(sanitizeLenient(title), 68);
            }
        } catch (Exception ignored) {
            // Fall through to content fallback
        }
        if (fallbackContent != null && !fallbackContent.isBlank()) {
            String cleaned = sanitizeLenient(fallbackContent);
            if (!cleaned.isBlank()) {
                return truncateCodePoints(cleaned, 68);
            }
        }
        return "Mẫu giao diện";
    }

    private String findFirstTitleText(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        if ("Text".equals(node.path("type").asString("")) && "title".equals(node.path("variant").asString(""))) {
            String text = node.path("text").asString("");
            if (!text.isBlank()) {
                return text;
            }
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                String found = findFirstTitleText(child);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private String sanitizeLenient(String raw) {
        String nfc = Normalizer.normalize(raw.replace("\u0000", ""), Normalizer.Form.NFC);
        return WHITESPACE_RE.matcher(CONTROL_OR_FORMAT_RE.matcher(nfc).replaceAll("")).replaceAll(" ").trim();
    }

    private String truncateCodePoints(String value, int maxCp) {
        if (value.codePointCount(0, value.length()) <= maxCp) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, maxCp)).trim();
    }

    private String resolveUniqueAutoName(String dbKey, String baseName) {
        String candidate = baseName.isBlank() ? "Mẫu giao diện" : baseName;
        if (!templateRepository.existsByDbKeyAndNameNormalized(dbKey, normalizeName(candidate))) {
            return candidate;
        }
        for (int i = 2; i <= MAX_TEMPLATES_PER_DB + 5; i++) {
            String suffixed = truncateCodePoints(candidate, 72) + " (" + i + ")";
            if (!templateRepository.existsByDbKeyAndNameNormalized(dbKey, normalizeName(suffixed))) {
                return suffixed;
            }
        }
        return truncateCodePoints(candidate, 68) + " (" + UUID.randomUUID().toString().substring(0, 6) + ")";
    }

    private UiTemplateSummaryResponse toSummary(UiTemplateRecord r) {
        return new UiTemplateSummaryResponse(
                r.id(),
                r.dbKey(),
                r.name(),
                r.pinned(),
                r.createdAt(),
                r.updatedAt()
        );
    }

    private Map<String, Object> parseStateMap(String stateJson) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (stateJson == null || stateJson.isBlank()) {
            return out;
        }
        try {
            JsonNode node = objectMapper.readTree(stateJson);
            if (node.isObject()) {
                for (Map.Entry<String, JsonNode> entry : node.properties()) {
                    out.put(entry.getKey(), objectMapper.treeToValue(entry.getValue(), Object.class));
                }
            }
        } catch (Exception ignored) {
            // Return empty map
        }
        return out;
    }

    private A2uiValidator.SurfaceMetadata parseMetadataJson(String canonicalDocJson) {
        try {
            return validator.extractSurfaceMetadata(objectMapper.readTree(canonicalDocJson));
        } catch (Exception ex) {
            throw new InvalidUiActionException("Stored template document is unreadable");
        }
    }

    private Map<String, Object> validateValues(
            Map<String, Object> rawValues,
            Map<String, A2uiValidator.InputFieldSpec> allowedInputs
    ) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        if (rawValues == null || rawValues.isEmpty()) {
            return sanitized;
        }
        for (Map.Entry<String, Object> entry : rawValues.entrySet()) {
            String key = entry.getKey();
            A2uiValidator.InputFieldSpec spec = allowedInputs.get(key);
            if (spec == null) {
                throw new InvalidUiActionException("Unknown input field: " + key);
            }
            Object val = entry.getValue();
            if (val == null) {
                continue;
            }
            Object validated = switch (spec.kind()) {
                case STRING -> {
                    if (!(val instanceof String s)) {
                        throw new InvalidUiActionException("Input '" + key + "' must be a string");
                    }
                    if (s.contains("\u0000") || s.length() > spec.maxLength()) {
                        throw new InvalidUiActionException("Invalid string value for '" + key + "'");
                    }
                    yield s;
                }
                case BOOLEAN -> {
                    if (!(val instanceof Boolean b)) {
                        throw new InvalidUiActionException("Input '" + key + "' must be a boolean");
                    }
                    yield b;
                }
                case OPTION -> {
                    if (!(val instanceof String s) || !spec.allowedOptions().contains(s)) {
                        throw new InvalidUiActionException("Invalid option for '" + key + "'");
                    }
                    yield s;
                }
                case NUMBER -> {
                    if (!(val instanceof Number n) || !Double.isFinite(n.doubleValue())) {
                        throw new InvalidUiActionException("Input '" + key + "' must be a finite number");
                    }
                    yield n;
                }
                case NONE -> throw new InvalidUiActionException("Component '" + key + "' does not accept values");
            };
            sanitized.put(key, validated);
        }
        return sanitized;
    }

    private List<String> findBoundTableIds(String canonicalDocJson, String queryKey) {
        try {
            JsonNode tree = objectMapper.readTree(canonicalDocJson);
            List<String> ids = new ArrayList<>();
            collectMatchingTableIds(tree.get("root"), queryKey, ids);
            return ids;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private void collectMatchingTableIds(JsonNode node, String queryKey, List<String> out) {
        if (node == null || !node.isObject()) {
            return;
        }
        if ("Table".equals(node.path("type").asString(""))) {
            String id = node.path("id").asString("");
            String prefix = "sql_tbl_" + queryKey;
            if (id.equals(prefix) || id.startsWith(prefix + "_")
                    || ("q1".equals(queryKey) && SqlViewAssembler.TABLE_NODE_ID.equals(id))) {
                out.add(id);
            }
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                collectMatchingTableIds(child, queryKey, out);
            }
        }
    }

    private String findMetaBadgeId(String canonicalDocJson, String queryKey) {
        try {
            JsonNode tree = objectMapper.readTree(canonicalDocJson);
            String exact = "q1".equals(queryKey) ? SqlViewAssembler.META_NODE_ID : "sql_meta_" + queryKey;
            if (hasNodeId(tree.get("root"), exact)) {
                return exact;
            }
            if ("q1".equals(queryKey) && hasNodeId(tree.get("root"), "sql_meta_q1")) {
                return "sql_meta_q1";
            }
            return null;
        } catch (Exception ex) {
            return null;
        }
    }

    private boolean hasNodeId(JsonNode node, String targetId) {
        if (node == null || !node.isObject()) {
            return false;
        }
        if (targetId.equals(node.path("id").asString(""))) {
            return true;
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                if (hasNodeId(child, targetId)) {
                    return true;
                }
            }
        }
        return false;
    }
}
