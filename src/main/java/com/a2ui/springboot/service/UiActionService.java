package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.SubmitUiActionRequest;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse;
import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.SqlQueryRecord;
import com.a2ui.springboot.entity.UiPatchLog;
import com.a2ui.springboot.entity.UiPatchOrigin;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.A2uiPatchEngine.AppliedPatchResult;
import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.entity.SqlWriteActionRecord;
import com.a2ui.springboot.repository.SqlWriteActionRecordRepository;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import com.a2ui.springboot.service.SqlExecutionService.WriteResult;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
 * Validates and persists user interactions (Button clicks + typed input values) on an A2UI surface.
 */
@Service
public class UiActionService {

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final UiPatchLogRepository patchLogRepository;
    private final A2uiValidator validator;
    private final A2uiPatchEngine patchEngine;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SqlQueryRecordRepository sqlQueryRecordRepository;
    private final SqlExecutionService sqlExecutionService;
    private final SqlViewAssembler sqlViewAssembler;
    private final UserDatabaseRegistry userDatabaseRegistry;
    private final SqlWriteActionRecordRepository sqlWriteActionRecordRepository;
    private final SchemaIntrospectionService schemaIntrospectionService;

    public UiActionService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(sessionRepository, messageRepository, null, null, validator, null, objectMapper, clock, null, null, null);
    }

    public UiActionService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            UiPatchLogRepository patchLogRepository,
            A2uiValidator validator,
            A2uiPatchEngine patchEngine,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(
                sessionRepository,
                messageRepository,
                surfaceRepository,
                patchLogRepository,
                validator,
                patchEngine,
                objectMapper,
                clock,
                null,
                null,
                null
        );
    }

    public UiActionService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            UiPatchLogRepository patchLogRepository,
            A2uiValidator validator,
            A2uiPatchEngine patchEngine,
            ObjectMapper objectMapper,
            Clock clock,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler
    ) {
        this(sessionRepository, messageRepository, surfaceRepository, patchLogRepository,
                validator, patchEngine, objectMapper, clock, sqlQueryRecordRepository,
                sqlExecutionService, sqlViewAssembler, null);
    }

    public UiActionService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            UiPatchLogRepository patchLogRepository,
            A2uiValidator validator,
            A2uiPatchEngine patchEngine,
            ObjectMapper objectMapper,
            Clock clock,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            UserDatabaseRegistry userDatabaseRegistry
    ) {
        this(sessionRepository, messageRepository, surfaceRepository, patchLogRepository,
                validator, patchEngine, objectMapper, clock, sqlQueryRecordRepository,
                sqlExecutionService, sqlViewAssembler, userDatabaseRegistry, null, null);
    }

    @Autowired
    public UiActionService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            UiPatchLogRepository patchLogRepository,
            A2uiValidator validator,
            A2uiPatchEngine patchEngine,
            ObjectMapper objectMapper,
            Clock clock,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            @Autowired(required = false) UserDatabaseRegistry userDatabaseRegistry,
            @Autowired(required = false) SqlWriteActionRecordRepository sqlWriteActionRecordRepository,
            @Autowired(required = false) SchemaIntrospectionService schemaIntrospectionService
    ) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.patchLogRepository = patchLogRepository;
        this.validator = validator;
        this.patchEngine = patchEngine;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.sqlQueryRecordRepository = sqlQueryRecordRepository;
        this.sqlExecutionService = sqlExecutionService;
        this.sqlViewAssembler = sqlViewAssembler;
        this.userDatabaseRegistry = userDatabaseRegistry;
        this.sqlWriteActionRecordRepository = sqlWriteActionRecordRepository;
        this.schemaIntrospectionService = schemaIntrospectionService;
    }

    @Transactional
    public ChatMessageResponse submitAction(
            UUID sessionId,
            UUID surfaceMessageId,
            SubmitUiActionRequest request,
            String rawIdempotencyKey
    ) {
        return submitAction(sessionId, surfaceMessageId, request, rawIdempotencyKey, new A2uiLogScope());
    }

    @Transactional
    public ChatMessageResponse submitAction(
            UUID sessionId,
            UUID surfaceMessageId,
            SubmitUiActionRequest request,
            String rawIdempotencyKey,
            A2uiLogScope scope
    ) {
        scope.phase("ACTION");
        String idempotencyKey = UiGenerationService.validateIdempotencyKey(rawIdempotencyKey);

        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        session.assertOpen();

        Optional<ChatMessage> replay = messageRepository.findBySession_IdAndClientRequestId(
                sessionId,
                idempotencyKey
        );
        if (replay.isPresent()) {
            scope.resultMessageId(replay.get().getId());
            return ChatDtoMapper.toResponse(replay.get());
        }

        ChatMessage surfaceMessage = messageRepository.findById(surfaceMessageId)
                .filter(m -> sessionId.equals(m.getSessionId()) && m.getKind() == ChatMessageKind.UI)
                .orElseThrow(() -> new UiMessageNotFoundException("UI message not found in session"));

        UiSurface lockedSurface = null;
        if (surfaceRepository != null) {
            lockedSurface = ensureAndLockSurface(surfaceMessage);
            if (request.baseRevision() != null && lockedSurface.getRevision() != request.baseRevision()) {
                throw new SurfaceRevisionConflictException(
                        "Surface revision mismatch: expected " + request.baseRevision()
                                + " but current is " + lockedSurface.getRevision(),
                        lockedSurface.getRevision()
                );
            }
        }

        A2uiValidator.SurfaceMetadata metadata = lockedSurface != null
                ? parseMetadataJson(lockedSurface.getDocument())
                : parseSurfaceMetadata(surfaceMessage);
        String buttonId = request.buttonId().strip();
        A2uiValidator.ButtonSpec buttonSpec = metadata.buttons().get(buttonId);
        if (buttonSpec == null) {
            if (lockedSurface != null && lockedSurface.getRevision() > 0) {
                throw new UiActionTargetGoneException("Button '" + buttonId + "' is no longer present on this surface");
            }
            throw new InvalidUiActionException("Unknown buttonId for this UI surface: " + buttonId);
        }
        if (buttonSpec.disabled()) {
            throw new UiActionAlreadySubmittedException("Button is disabled on this UI surface");
        }

        String onceLockKey = null;
        if (buttonSpec.once()) {
            onceLockKey = surfaceMessageId + ":" + buttonId;
            if (messageRepository.existsBySession_IdAndOnceLockKey(sessionId, onceLockKey)) {
                throw new UiActionAlreadySubmittedException("Action already submitted for this button");
            }
        }

        Map<String, Object> sanitizedValues = validateValues(request.values(), metadata.inputFields());

        List<ObjectNode> extraUiPatches = new ArrayList<>();
        String writeSummarySuffix = "";
        Matcher refreshMatcher = Pattern.compile("^sql_refresh(?:_(q[1-9]))?$").matcher(buttonSpec.action());
        Matcher writeMatcher = Pattern.compile("^sql_write(?:_(w[1-9]))?$").matcher(buttonSpec.action());
        if (refreshMatcher.matches()) {
            if (sqlQueryRecordRepository == null || sqlExecutionService == null || sqlViewAssembler == null) {
                throw new InvalidUiActionException("SQL refresh is not available");
            }
            String queryKey = refreshMatcher.group(1) != null ? refreshMatcher.group(1) : "q1";
            SqlQueryRecord sqlRecord = sqlQueryRecordRepository
                    .findBySurfaceMessageIdAndSessionIdAndQueryKey(surfaceMessageId, sessionId, queryKey)
                    .orElseThrow(() -> new InvalidUiActionException("No SQL query '" + queryKey + "' is bound to this surface"));

            String canonicalDocJson = lockedSurface != null ? lockedSurface.getDocument() : null;
            List<String> tableIds = findBoundTableIds(canonicalDocJson, queryKey);
            if (tableIds.isEmpty()) {
                throw new UiActionTargetGoneException("No Table node bound to '" + queryKey + "' on this surface");
            }
            String metaId = findMetaBadgeId(canonicalDocJson, queryKey);
            String safeSql = SqlReadOnlyGuard.validateReadOnlySelect(sqlRecord.getSqlText());
            String sessionDbKey = session.getDbKey() != null ? session.getDbKey() : UserDatabaseRegistry.DEFAULT_KEY;
            if (!sessionDbKey.equals(sqlRecord.getDbKey())) {
                throw new DatabaseMismatchException(sqlRecord.getDbKey(), sessionDbKey);
            }
            UserDatabaseRegistry.UserDatabase targetDb = userDatabaseRegistry != null
                    ? userDatabaseRegistry.require(sqlRecord.getDbKey())
                    : null;
            SqlResultSet refreshed = sqlExecutionService.executeReadOnly(safeSql, targetDb);
            extraUiPatches.addAll(sqlViewAssembler.buildRefreshUiPatch(refreshed, tableIds, metaId));
        } else if (writeMatcher.matches()) {
            if (sqlWriteActionRecordRepository == null || sqlExecutionService == null) {
                throw new InvalidUiActionException("SQL write action is not available");
            }
            String actionKey = writeMatcher.group(1) != null ? writeMatcher.group(1) : "w1";
            SqlWriteActionRecord writeRecord = sqlWriteActionRecordRepository
                    .findBySurfaceMessageIdAndSessionIdAndActionKey(surfaceMessageId, sessionId, actionKey)
                    .orElseThrow(() -> new InvalidUiActionException("No SQL write '" + actionKey + "' is bound to this surface"));

            String sessionDbKey = session.getDbKey() != null ? session.getDbKey() : UserDatabaseRegistry.DEFAULT_KEY;
            if (!sessionDbKey.equals(writeRecord.dbKey())) {
                throw new DatabaseMismatchException(writeRecord.dbKey(), sessionDbKey);
            }
            UserDatabaseRegistry.UserDatabase targetDb = userDatabaseRegistry != null
                    ? userDatabaseRegistry.require(writeRecord.dbKey())
                    : null;
            SchemaSnapshot schema = schemaIntrospectionService != null
                    ? schemaIntrospectionService.getSnapshot(writeRecord.dbKey())
                    : null;

            Map<String, Object> mergedParams = mergeSurfaceStateAndInputs(lockedSurface, sanitizedValues);
            WriteResult writeResult = sqlExecutionService.executeWrite(
                    writeRecord.sqlText(),
                    mergedParams,
                    schema,
                    targetDb
            );
            writeSummarySuffix = " (" + writeResult.affectedRows() + " row(s) affected)";

            if (sqlQueryRecordRepository != null && sqlViewAssembler != null && lockedSurface != null) {
                String canonicalDocJson = lockedSurface.getDocument();
                List<SqlQueryRecord> boundQueries = sqlQueryRecordRepository
                        .findAllBySurfaceMessageIdAndSessionId(surfaceMessageId, sessionId);
                for (SqlQueryRecord qRec : boundQueries) {
                    List<String> tableIds = findBoundTableIds(canonicalDocJson, qRec.getQueryKey());
                    if (!tableIds.isEmpty()) {
                        String metaId = findMetaBadgeId(canonicalDocJson, qRec.getQueryKey());
                        String safeSql = SqlReadOnlyGuard.validateReadOnlySelect(qRec.getSqlText());
                        SqlResultSet refreshed = sqlExecutionService.executeReadOnly(safeSql, targetDb);
                        extraUiPatches.addAll(sqlViewAssembler.buildRefreshUiPatch(refreshed, tableIds, metaId));
                    }
                }
            }
        }

        Map<String, Object> actionPayload = new LinkedHashMap<>();
        actionPayload.put("sourceMessageId", surfaceMessageId.toString());
        actionPayload.put("buttonId", buttonId);
        actionPayload.put("action", buttonSpec.action());
        actionPayload.put("values", sanitizedValues);

        String serializedPayload = objectMapper.writeValueAsString(actionPayload);
        scope.responseChars(serializedPayload.length());
        String summary = buildSummary(buttonSpec.action(), sanitizedValues) + writeSummarySuffix;
        Instant now = clock.instant();

        ChatMessage saved = messageRepository.saveAndFlush(
                ChatMessage.createActionMessage(
                        session,
                        summary,
                        serializedPayload,
                        now,
                        surfaceMessageId,
                        idempotencyKey,
                        onceLockKey
                )
        );
        scope.resultMessageId(saved.getId());

        UiPatchEnvelopeResponse patchEnvelope = null;
        Long currentRevision = null;
        if (lockedSurface != null && patchEngine != null) {
            patchEnvelope = applyActionSurfaceMutation(
                    lockedSurface,
                    buttonId,
                    buttonSpec.once(),
                    sanitizedValues,
                    extraUiPatches,
                    idempotencyKey,
                    saved.getId(),
                    now
            );
            currentRevision = lockedSurface.getRevision();
        }
        return ChatDtoMapper.toActionResponse(saved, currentRevision, patchEnvelope);
    }

    private UiSurface ensureAndLockSurface(ChatMessage surfaceMessage) {
        if (surfaceRepository.findBySurfaceMessageIdAndSessionId(
                surfaceMessage.getId(), surfaceMessage.getSessionId()).isEmpty()) {
            JsonNode raw = objectMapper.readTree(surfaceMessage.getPayload());
            String canonicalDoc = validator.validateAndCanonicalize(raw);
            Map<String, Object> initState = validator.extractInitialState(objectMapper.readTree(canonicalDoc));
            surfaceRepository.insertIfAbsent(
                    surfaceMessage.getId(),
                    surfaceMessage.getSessionId(),
                    canonicalDoc,
                    objectMapper.writeValueAsString(initState),
                    surfaceMessage.getCreatedAt() != null ? surfaceMessage.getCreatedAt() : clock.instant()
            );
        }
        return surfaceRepository.findForUpdate(surfaceMessage.getId(), surfaceMessage.getSessionId())
                .orElseThrow(() -> new UiMessageNotFoundException("UI surface not found"));
    }

    private UiPatchEnvelopeResponse applyActionSurfaceMutation(
            UiSurface lockedSurface,
            String buttonId,
            boolean once,
            Map<String, Object> sanitizedValues,
            List<ObjectNode> extraUiPatches,
            String idempotencyKey,
            UUID actionMessageId,
            Instant now
    ) {
        if (sanitizedValues.isEmpty() && !once && (extraUiPatches == null || extraUiPatches.isEmpty())) {
            return null;
        }
        ObjectNode patchRoot = objectMapper.createObjectNode();
        if (!sanitizedValues.isEmpty()) {
            ObjectNode statePatch = objectMapper.createObjectNode();
            ObjectNode setObj = objectMapper.createObjectNode();
            for (Map.Entry<String, Object> entry : sanitizedValues.entrySet()) {
                setObj.set(entry.getKey(), objectMapper.valueToTree(entry.getValue()));
            }
            statePatch.set("set", setObj);
            patchRoot.set("statePatch", statePatch);
        }
        if (once || (extraUiPatches != null && !extraUiPatches.isEmpty())) {
            ArrayNode uiPatchArr = objectMapper.createArrayNode();
            if (once) {
                ObjectNode disableOp = objectMapper.createObjectNode();
                disableOp.put("op", "updateProps");
                disableOp.put("id", buttonId);
                ObjectNode props = objectMapper.createObjectNode();
                props.put("dis", true);
                disableOp.set("props", props);
                uiPatchArr.add(disableOp);
            }
            if (extraUiPatches != null) {
                for (ObjectNode extra : extraUiPatches) {
                    uiPatchArr.add(extra);
                }
            }
            patchRoot.set("uiPatch", uiPatchArr);
        }

        long fromRev = lockedSurface.getRevision();
        boolean isServerPatch = extraUiPatches != null && !extraUiPatches.isEmpty();
        AppliedPatchResult applied = isServerPatch
                ? patchEngine.applyServerPatch(
                        lockedSurface.getDocument(),
                        lockedSurface.getState(),
                        patchRoot,
                        Set.of()
                )
                : patchEngine.apply(
                        lockedSurface.getDocument(),
                        lockedSurface.getState(),
                        patchRoot,
                        Set.of()
                );
        long toRev = fromRev + 1;
        lockedSurface.applyRevision(toRev, applied.nextCanonicalDocJson(), applied.nextStateJson(), now);
        surfaceRepository.saveAndFlush(lockedSurface);

        if (patchLogRepository != null) {
            String statePatchJson = applied.statePatch() != null
                    ? objectMapper.writeValueAsString(applied.statePatch())
                    : null;
            String uiPatchJson = !applied.compactUiPatch().isEmpty()
                    ? objectMapper.writeValueAsString(applied.compactUiPatch())
                    : null;
            patchLogRepository.saveAndFlush(
                    UiPatchLog.create(
                            lockedSurface.getSurfaceMessageId(),
                            lockedSurface.getSessionId(),
                            fromRev,
                            toRev,
                            UiPatchOrigin.ACTION,
                            statePatchJson,
                            uiPatchJson,
                            idempotencyKey,
                            actionMessageId,
                            now
                    )
            );
        }
        return new UiPatchEnvelopeResponse(
                lockedSurface.getSurfaceMessageId(),
                fromRev,
                toRev,
                applied.statePatch(),
                applied.compactUiPatch().isEmpty() ? null : applied.compactUiPatch(),
                actionMessageId
        );
    }

    private A2uiValidator.SurfaceMetadata parseMetadataJson(String canonicalDocJson) {
        try {
            JsonNode tree = objectMapper.readTree(canonicalDocJson);
            return validator.extractSurfaceMetadata(tree);
        } catch (Exception ex) {
            throw new InvalidUiActionException("Stored UI surface payload is unreadable");
        }
    }

    private A2uiValidator.SurfaceMetadata parseSurfaceMetadata(ChatMessage surfaceMessage) {
        try {
            JsonNode tree = objectMapper.readTree(surfaceMessage.getPayload());
            return validator.extractSurfaceMetadata(tree);
        } catch (Exception ex) {
            throw new InvalidUiActionException("Stored UI surface payload is unreadable");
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
            A2uiValidator.InputFieldSpec fieldSpec = allowedInputs.get(key);
            if (fieldSpec == null) {
                throw new InvalidUiActionException("Unknown input field: " + key);
            }
            Object val = entry.getValue();
            if (val == null) {
                continue;
            }
            sanitized.put(key, validateTypedValue(key, val, fieldSpec));
        }
        return sanitized;
    }

    private Object validateTypedValue(String key, Object val, A2uiValidator.InputFieldSpec spec) {
        return switch (spec.kind()) {
            case STRING -> {
                if (!(val instanceof String s)) {
                    throw new InvalidUiActionException("Input '" + key + "' must be a string");
                }
                if (s.contains("\u0000")) {
                    throw new InvalidUiActionException("Input value must not contain null characters");
                }
                if (s.length() > spec.maxLength()) {
                    throw new InvalidUiActionException("Input '" + key + "' exceeds maxLength " + spec.maxLength());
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
                if (!(val instanceof String s)) {
                    throw new InvalidUiActionException("Input '" + key + "' must be a string option");
                }
                if (!spec.allowedOptions().contains(s)) {
                    throw new InvalidUiActionException("Invalid option for '" + key + "': " + s);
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
    }

    private Map<String, Object> mergeSurfaceStateAndInputs(
            UiSurface lockedSurface,
            Map<String, Object> sanitizedValues
    ) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (lockedSurface != null && lockedSurface.getState() != null && !lockedSurface.getState().isBlank()) {
            try {
                JsonNode stateNode = objectMapper.readTree(lockedSurface.getState());
                if (stateNode.isObject()) {
                    for (Map.Entry<String, JsonNode> field : stateNode.properties()) {
                        merged.put(field.getKey(), objectMapper.treeToValue(field.getValue(), Object.class));
                    }
                }
            } catch (Exception ignored) {
                // Fall back to request values only
            }
        }
        if (sanitizedValues != null) {
            merged.putAll(sanitizedValues);
        }
        return merged;
    }

    private String buildSummary(String actionName, Map<String, Object> values) {
        String base = values.isEmpty()
                ? "Action: " + actionName
                : "Action: " + actionName + " (" + values.size() + " fields)";
        return base.length() > ChatConstraints.MAX_CONTENT_LENGTH
                ? base.substring(0, ChatConstraints.MAX_CONTENT_LENGTH)
                : base;
    }

    private List<String> findBoundTableIds(String canonicalDocJson, String queryKey) {
        if (canonicalDocJson == null || canonicalDocJson.isBlank()) {
            return "q1".equals(queryKey) ? List.of(SqlViewAssembler.TABLE_NODE_ID) : List.of();
        }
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
        if (canonicalDocJson == null || canonicalDocJson.isBlank()) {
            return "q1".equals(queryKey) ? SqlViewAssembler.META_NODE_ID : null;
        }
        try {
            JsonNode tree = objectMapper.readTree(canonicalDocJson);
            String candidate = "sql_meta_" + queryKey;
            if (hasNodeId(tree.get("root"), candidate)) {
                return candidate;
            }
            if ("q1".equals(queryKey) && hasNodeId(tree.get("root"), SqlViewAssembler.META_NODE_ID)) {
                return SqlViewAssembler.META_NODE_ID;
            }
            return null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean hasNodeId(JsonNode node, String targetId) {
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
