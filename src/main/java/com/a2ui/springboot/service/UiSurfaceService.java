package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.EditUiSurfaceRequest;
import com.a2ui.springboot.dto.StateUpdateRequest;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse.StatePatchDto;
import com.a2ui.springboot.dto.UiSurfaceSnapshotResponse;
import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.UiPatchLog;
import com.a2ui.springboot.entity.UiPatchOrigin;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.A2uiPatchEngine.AppliedPatchResult;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Manages authoritative UiSurface snapshots, state-only updates, and targeted /edit UI patches.
 */
@Service
public class UiSurfaceService {

    private static final int MAX_CONCURRENT_EDITS = 4;

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final UiPatchLogRepository patchLogRepository;
    private final TransactionTemplate transactionTemplate;
    private final LlmClient llmClient;
    private final A2uiPromptBuilder promptBuilder;
    private final A2uiValidator validator;
    private final A2uiPatchEngine patchEngine;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private final ConcurrentHashMap<UUID, Boolean> inFlightBySurface = new ConcurrentHashMap<>();
    private final Semaphore globalPermits = new Semaphore(MAX_CONCURRENT_EDITS);

    public UiSurfaceService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            UiPatchLogRepository patchLogRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiPromptBuilder promptBuilder,
            A2uiValidator validator,
            A2uiPatchEngine patchEngine,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.patchLogRepository = patchLogRepository;
        this.transactionTemplate = transactionTemplate;
        this.llmClient = llmClient;
        this.promptBuilder = promptBuilder;
        this.validator = validator;
        this.patchEngine = patchEngine;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Transactional
    public UiSurface ensureSurfaceExists(ChatMessage uiMessage) {
        Optional<UiSurface> existing = surfaceRepository.findBySurfaceMessageIdAndSessionId(
                uiMessage.getId(),
                uiMessage.getSessionId()
        );
        if (existing.isPresent()) {
            return existing.get();
        }
        return backfillSurface(uiMessage);
    }

    @Transactional
    public UiSurfaceSnapshotResponse getSnapshot(UUID sessionId, UUID surfaceMessageId) {
        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        ChatMessage uiMsg = requireUiMessage(session.getId(), surfaceMessageId);
        UiSurface surface = ensureSurfaceExists(uiMsg);
        return toSnapshot(surface);
    }

    public UiPatchEnvelopeResponse editUi(
            UUID sessionId,
            UUID surfaceMessageId,
            EditUiSurfaceRequest request,
            String rawIdempotencyKey,
            A2uiLogScope scope
    ) {
        scope.phase("VALIDATE");
        String idempotencyKey = UiGenerationService.validateIdempotencyKey(rawIdempotencyKey);
        String prompt = validatePrompt(request.prompt());
        String targetId = validateOptionalTargetId(request.targetId());

        if (inFlightBySurface.putIfAbsent(surfaceMessageId, Boolean.TRUE) != null) {
            throw new UiGenerationInFlightException("A UI edit is already in progress for this surface");
        }

        try {
            scope.phase("TX1");
            EditPhase1 phase1 = transactionTemplate.execute(status ->
                    executeEditPhase1(sessionId, surfaceMessageId, request.baseRevision(), prompt, request.state(), idempotencyKey)
            );
            if (phase1 == null) {
                throw new IllegalStateException("Edit Phase 1 returned null");
            }
            if (phase1.userMessageId() != null) {
                scope.userMessageId(phase1.userMessageId());
            }
            if (phase1.replayEnvelope() != null) {
                scope.resultMessageId(surfaceMessageId);
                return phase1.replayEnvelope();
            }

            if (!llmClient.isConfigured()) {
                scope.phase("LLM");
                throw new LlmException(ErrorCode.NOT_CONFIGURED, "LLM service is not configured");
            }
            if (!globalPermits.tryAcquire()) {
                scope.phase("LLM");
                throw new LocalRateLimitException("Too many concurrent UI edits", 5);
            }

            AppliedPatchResult preValidated;
            long llmStart = System.nanoTime();
            try {
                scope.phase("LLM");
                preValidated = callLlmForEditWithSingleRepair(
                        phase1.compactDocJson(),
                        phase1.effectiveStateJson(),
                        phase1.canonicalDocJson(),
                        targetId,
                        prompt,
                        phase1.lockedOnceButtons(),
                        scope
                );
            } finally {
                scope.llmLatencyMs(Math.max(0L, (System.nanoTime() - llmStart) / 1_000_000L));
                globalPermits.release();
            }

            scope.responseChars(preValidated.nextCompactDocJson().length());
            return commitPatchPhase2(
                    sessionId,
                    surfaceMessageId,
                    request.baseRevision(),
                    UiPatchOrigin.EDIT_PROMPT,
                    idempotencyKey,
                    phase1.userMessage(),
                    buildPatchEnvelopeJson(preValidated.statePatch(), preValidated.compactUiPatch()),
                    scope
            );
        } finally {
            inFlightBySurface.remove(surfaceMessageId);
        }
    }

    public UiPatchEnvelopeResponse updateState(
            UUID sessionId,
            UUID surfaceMessageId,
            StateUpdateRequest request,
            String rawIdempotencyKey,
            A2uiLogScope scope
    ) {
        scope.phase("VALIDATE");
        String idempotencyKey = UiGenerationService.validateIdempotencyKey(rawIdempotencyKey);
        boolean hasDirectPatch = request.statePatch() != null && !request.statePatch().isEmpty();
        boolean hasPrompt = request.prompt() != null && !request.prompt().isBlank();
        if (!hasDirectPatch && !hasPrompt) {
            throw new InvalidUiPatchException("State update requires either statePatch or prompt");
        }
        String prompt = hasPrompt ? validatePrompt(request.prompt()) : null;

        if (hasDirectPatch && !hasPrompt) {
            scope.phase("TX_STATE");
            JsonNode directPatchEnvelope = buildDirectStatePatchJson(request.statePatch());
            return commitPatchPhase2(
                    sessionId,
                    surfaceMessageId,
                    request.baseRevision(),
                    UiPatchOrigin.STATE_UPDATE,
                    idempotencyKey,
                    null,
                    directPatchEnvelope,
                    scope
            );
        }

        if (inFlightBySurface.putIfAbsent(surfaceMessageId, Boolean.TRUE) != null) {
            throw new UiGenerationInFlightException("A surface update is already in progress");
        }
        try {
            scope.phase("TX1");
            EditPhase1 phase1 = transactionTemplate.execute(status ->
                    executeStatePhase1(
                            sessionId,
                            surfaceMessageId,
                            request.baseRevision(),
                            prompt,
                            request.state(),
                            request.statePatch(),
                            idempotencyKey
                    )
            );
            if (phase1 == null) {
                throw new IllegalStateException("State Phase 1 returned null");
            }
            if (phase1.userMessageId() != null) {
                scope.userMessageId(phase1.userMessageId());
            }
            if (phase1.replayEnvelope() != null) {
                scope.resultMessageId(surfaceMessageId);
                return phase1.replayEnvelope();
            }

            if (!llmClient.isConfigured()) {
                scope.phase("LLM");
                throw new LlmException(ErrorCode.NOT_CONFIGURED, "LLM service is not configured");
            }
            if (!globalPermits.tryAcquire()) {
                scope.phase("LLM");
                throw new LocalRateLimitException("Too many concurrent state updates", 5);
            }

            AppliedPatchResult preValidated;
            long llmStart = System.nanoTime();
            try {
                scope.phase("LLM");
                preValidated = callLlmForStateWithSingleRepair(
                        phase1.effectiveStateJson(),
                        phase1.canonicalDocJson(),
                        prompt,
                        phase1.lockedOnceButtons(),
                        scope
                );
            } finally {
                scope.llmLatencyMs(Math.max(0L, (System.nanoTime() - llmStart) / 1_000_000L));
                globalPermits.release();
            }

            scope.responseChars(preValidated.nextStateJson().length());
            return commitPatchPhase2(
                    sessionId,
                    surfaceMessageId,
                    request.baseRevision(),
                    UiPatchOrigin.STATE_UPDATE,
                    idempotencyKey,
                    phase1.userMessage(),
                    buildPatchEnvelopeJson(preValidated.statePatch(), List.of()),
                    scope
            );
        } finally {
            inFlightBySurface.remove(surfaceMessageId);
        }
    }

    private EditPhase1 executeEditPhase1(
            UUID sessionId,
            UUID surfaceMessageId,
            long baseRevision,
            String prompt,
            Map<String, Object> clientState,
            String idempotencyKey
    ) {
        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        session.assertOpen();
        ChatMessage uiMsg = requireUiMessage(sessionId, surfaceMessageId);

        Optional<UiPatchLog> replay = patchLogRepository.findBySurfaceMessageIdAndClientRequestId(
                surfaceMessageId,
                idempotencyKey
        );
        if (replay.isPresent()) {
            return new EditPhase1(null, null, null, null, Set.of(), toEnvelopeResponse(replay.get()));
        }

        UiSurface surface = ensureSurfaceExists(uiMsg);
        if (surface.getRevision() != baseRevision) {
            throw new SurfaceRevisionConflictException(
                    "Surface revision mismatch: expected " + baseRevision + " but current is " + surface.getRevision(),
                    surface.getRevision()
            );
        }

        String effectiveStateJson = mergeOptionalClientState(surface.getState(), clientState);
        String compactDocJson = toCompactDocJson(surface.getDocument());
        Set<String> lockedOnce = loadLockedOnceButtonIds(sessionId, surfaceMessageId);

        ChatMessage userMsg = messageRepository.findBySession_IdAndClientRequestId(sessionId, idempotencyKey)
                .orElseGet(() -> messageRepository.saveAndFlush(
                        ChatMessage.createUserMessage(session, "/edit " + prompt, clock.instant(), idempotencyKey)
                ));
        return new EditPhase1(
                userMsg,
                compactDocJson,
                surface.getDocument(),
                effectiveStateJson,
                lockedOnce,
                null
        );
    }

    private EditPhase1 executeStatePhase1(
            UUID sessionId,
            UUID surfaceMessageId,
            long baseRevision,
            String prompt,
            Map<String, Object> clientState,
            Map<String, Object> clientStateDelta,
            String idempotencyKey
    ) {
        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        session.assertOpen();
        ChatMessage uiMsg = requireUiMessage(sessionId, surfaceMessageId);

        Optional<UiPatchLog> replay = patchLogRepository.findBySurfaceMessageIdAndClientRequestId(
                surfaceMessageId,
                idempotencyKey
        );
        if (replay.isPresent()) {
            return new EditPhase1(null, null, null, null, Set.of(), toEnvelopeResponse(replay.get()));
        }

        UiSurface surface = ensureSurfaceExists(uiMsg);
        if (surface.getRevision() != baseRevision) {
            throw new SurfaceRevisionConflictException(
                    "Surface revision mismatch: expected " + baseRevision + " but current is " + surface.getRevision(),
                    surface.getRevision()
            );
        }

        String merged = mergeOptionalClientState(surface.getState(), clientState);
        merged = mergeOptionalClientState(merged, clientStateDelta);
        Set<String> lockedOnce = loadLockedOnceButtonIds(sessionId, surfaceMessageId);

        ChatMessage userMsg = messageRepository.findBySession_IdAndClientRequestId(sessionId, idempotencyKey)
                .orElseGet(() -> messageRepository.saveAndFlush(
                        ChatMessage.createUserMessage(session, prompt, clock.instant(), idempotencyKey)
                ));
        return new EditPhase1(
                userMsg,
                null,
                surface.getDocument(),
                merged,
                lockedOnce,
                null
        );
    }

    private UiPatchEnvelopeResponse commitPatchPhase2(
            UUID sessionId,
            UUID surfaceMessageId,
            long baseRevision,
            UiPatchOrigin origin,
            String idempotencyKey,
            ChatMessage sourceUserMessage,
            JsonNode rawPatchEnvelope,
            A2uiLogScope scope
    ) {
        UUID sourceUserMessageId = sourceUserMessage != null ? sourceUserMessage.getId() : null;
        ChatMessageResponse sourceUserResponse = sourceUserMessage != null
                ? ChatDtoMapper.toResponse(sourceUserMessage)
                : null;
        scope.phase("TX2");
        UiPatchEnvelopeResponse response = transactionTemplate.execute(status -> {
            ChatSession session = sessionRepository.findById(sessionId)
                    .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
            session.assertOpen();
            ChatMessage uiMsg = requireUiMessage(sessionId, surfaceMessageId);

            Optional<UiPatchLog> replay = patchLogRepository.findBySurfaceMessageIdAndClientRequestId(
                    surfaceMessageId,
                    idempotencyKey
            );
            if (replay.isPresent()) {
                return toEnvelopeResponse(replay.get());
            }

            ensureSurfaceExists(uiMsg);
            UiSurface lockedSurface = surfaceRepository.findForUpdate(surfaceMessageId, sessionId)
                    .orElseThrow(() -> new UiMessageNotFoundException("UI surface not found"));

            if (lockedSurface.getRevision() != baseRevision) {
                throw new SurfaceRevisionConflictException(
                        "Surface revision mismatch: expected " + baseRevision
                                + " but current is " + lockedSurface.getRevision(),
                        lockedSurface.getRevision()
                );
            }

            Set<String> lockedOnce = loadLockedOnceButtonIds(sessionId, surfaceMessageId);
            AppliedPatchResult applied = patchEngine.apply(
                    lockedSurface.getDocument(),
                    lockedSurface.getState(),
                    rawPatchEnvelope,
                    lockedOnce
            );

            long nextRev = baseRevision + 1;
            Instant now = clock.instant();
            lockedSurface.applyRevision(nextRev, applied.nextCanonicalDocJson(), applied.nextStateJson(), now);
            surfaceRepository.saveAndFlush(lockedSurface);

            String statePatchJson = applied.statePatch() != null
                    ? objectMapper.writeValueAsString(applied.statePatch())
                    : null;
            String uiPatchJson = !applied.compactUiPatch().isEmpty()
                    ? objectMapper.writeValueAsString(applied.compactUiPatch())
                    : null;

            UiPatchLog patchLog = patchLogRepository.saveAndFlush(
                    UiPatchLog.create(
                            surfaceMessageId,
                            sessionId,
                            baseRevision,
                            nextRev,
                            origin,
                            statePatchJson,
                            uiPatchJson,
                            idempotencyKey,
                            sourceUserMessageId,
                            now
                    )
            );
            return new UiPatchEnvelopeResponse(
                    surfaceMessageId,
                    patchLog.getFromRevision(),
                    patchLog.getToRevision(),
                    applied.statePatch(),
                    applied.compactUiPatch().isEmpty() ? null : applied.compactUiPatch(),
                    sourceUserMessageId,
                    sourceUserResponse
            );
        });
        if (response == null) {
            throw new IllegalStateException("Patch commit transaction returned null");
        }
        scope.resultMessageId(surfaceMessageId);
        return response;
    }

    private AppliedPatchResult callLlmForEditWithSingleRepair(
            String compactDocJson,
            String stateJson,
            String canonicalDocJson,
            String targetId,
            String prompt,
            Set<String> lockedOnce,
            A2uiLogScope scope
    ) {
        String sysPrompt = promptBuilder.buildUiEditSystemPrompt();
        try {
            JsonNode first = llmClient.generateWithPrompts(
                    sysPrompt,
                    promptBuilder.buildUiEditUserPrompt(compactDocJson, stateJson, targetId, prompt, null)
            );
            return patchEngine.apply(canonicalDocJson, stateJson, first, lockedOnce);
        } catch (LlmException | InvalidUiPatchException firstEx) {
            if (firstEx instanceof LlmException llmEx && llmEx.getErrorCode() != ErrorCode.INVALID_OUTPUT) {
                throw llmEx;
            }
            scope.retryCount(1);
            JsonNode repaired = llmClient.generateWithPrompts(
                    sysPrompt,
                    promptBuilder.buildUiEditUserPrompt(compactDocJson, stateJson, targetId, prompt, firstEx.getMessage())
            );
            try {
                return patchEngine.apply(canonicalDocJson, stateJson, repaired, lockedOnce);
            } catch (InvalidUiPatchException retryEx) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM returned invalid UI patch: " + retryEx.getMessage(), null, retryEx);
            }
        }
    }

    private AppliedPatchResult callLlmForStateWithSingleRepair(
            String stateJson,
            String canonicalDocJson,
            String prompt,
            Set<String> lockedOnce,
            A2uiLogScope scope
    ) {
        String sysPrompt = promptBuilder.buildStateUpdateSystemPrompt();
        try {
            JsonNode first = llmClient.generateWithPrompts(
                    sysPrompt,
                    promptBuilder.buildStateUpdateUserPrompt(stateJson, prompt, null)
            );
            return validateStateOnlyLlmOutput(canonicalDocJson, stateJson, first, lockedOnce);
        } catch (LlmException | InvalidUiPatchException firstEx) {
            if (firstEx instanceof LlmException llmEx && llmEx.getErrorCode() != ErrorCode.INVALID_OUTPUT) {
                throw llmEx;
            }
            scope.retryCount(1);
            JsonNode repaired = llmClient.generateWithPrompts(
                    sysPrompt,
                    promptBuilder.buildStateUpdateUserPrompt(stateJson, prompt, firstEx.getMessage())
            );
            try {
                return validateStateOnlyLlmOutput(canonicalDocJson, stateJson, repaired, lockedOnce);
            } catch (InvalidUiPatchException retryEx) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM returned invalid state patch: " + retryEx.getMessage(), null, retryEx);
            }
        }
    }

    private AppliedPatchResult validateStateOnlyLlmOutput(
            String canonicalDocJson,
            String stateJson,
            JsonNode llmJson,
            Set<String> lockedOnce
    ) {
        if (llmJson == null || !llmJson.isObject() || llmJson.has("uiPatch")) {
            throw new InvalidUiPatchException("State-update LLM output must contain only 'statePatch'");
        }
        return patchEngine.apply(canonicalDocJson, stateJson, llmJson, lockedOnce);
    }

    private UiSurface backfillSurface(ChatMessage uiMsg) {
        JsonNode raw = objectMapper.readTree(uiMsg.getPayload());
        JsonNode canonicalTree = validator.toCanonicalObject(raw);
        A2uiNodeIds.backfillContainerIds(canonicalTree, validator.catalog());
        String canonicalDoc = validator.validateAndCanonicalize(canonicalTree);
        Map<String, Object> initialState = validator.extractInitialState(canonicalTree);
        String stateJson = objectMapper.writeValueAsString(initialState);
        Instant created = uiMsg.getCreatedAt() != null ? uiMsg.getCreatedAt() : clock.instant();
        surfaceRepository.insertIfAbsent(
                uiMsg.getId(),
                uiMsg.getSessionId(),
                canonicalDoc,
                stateJson,
                created
        );
        return surfaceRepository.findBySurfaceMessageIdAndSessionId(uiMsg.getId(), uiMsg.getSessionId())
                .orElseThrow(() -> new IllegalStateException("Failed to initialize UiSurface"));
    }

    public UiSurfaceSnapshotResponse toSnapshot(UiSurface surface) {
        JsonNode canonical = objectMapper.readTree(surface.getDocument());
        A2uiNodeIds.backfillContainerIds(canonical, validator.catalog());
        JsonNode compactDoc = validator.toCompactObject(canonical);
        Map<String, Object> state = parseStateToMap(surface.getState());
        return new UiSurfaceSnapshotResponse(
                surface.getSurfaceMessageId(),
                surface.getRevision(),
                compactDoc,
                state
        );
    }

    public JsonNode toCompactDocNode(UiSurface surface) {
        JsonNode canonical = objectMapper.readTree(surface.getDocument());
        A2uiNodeIds.backfillContainerIds(canonical, validator.catalog());
        return validator.toCompactObject(canonical);
    }

    public Map<String, Object> parseStateToMap(String stateJson) {
        if (stateJson == null || stateJson.isBlank()) {
            return Map.of();
        }
        JsonNode node = objectMapper.readTree(stateJson);
        return Collections.unmodifiableMap(validator.validateStateObject(node));
    }

    public Set<String> loadLockedOnceButtonIds(UUID sessionId, UUID surfaceMessageId) {
        List<String> keys = messageRepository.findOnceLockKeysBySurface(sessionId, surfaceMessageId);
        if (keys == null || keys.isEmpty()) {
            return Set.of();
        }
        String prefix = surfaceMessageId + ":";
        Set<String> locked = new HashSet<>();
        for (String key : keys) {
            if (key != null && key.startsWith(prefix)) {
                locked.add(key.substring(prefix.length()));
            }
        }
        return Set.copyOf(locked);
    }

    private ChatMessage requireUiMessage(UUID sessionId, UUID surfaceMessageId) {
        return messageRepository.findById(surfaceMessageId)
                .filter(m -> sessionId.equals(m.getSessionId()) && m.getKind() == ChatMessageKind.UI)
                .orElseThrow(() -> new UiMessageNotFoundException("UI message not found in session"));
    }

    private String toCompactDocJson(String canonicalDocJson) {
        JsonNode canonical = objectMapper.readTree(canonicalDocJson);
        A2uiNodeIds.backfillContainerIds(canonical, validator.catalog());
        return objectMapper.writeValueAsString(validator.toCompactObject(canonical));
    }

    private String mergeOptionalClientState(String baseStateJson, Map<String, Object> delta) {
        Map<String, Object> base = new LinkedHashMap<>(parseStateToMap(baseStateJson));
        if (delta == null || delta.isEmpty()) {
            return objectMapper.writeValueAsString(base);
        }
        for (Map.Entry<String, Object> entry : delta.entrySet()) {
            try {
                String key = validator.validateStateKey(entry.getKey());
                if (entry.getValue() == null) {
                    base.remove(key);
                } else {
                    JsonNode valNode = objectMapper.valueToTree(entry.getValue());
                    base.put(key, validator.validateStatePrimitive(key, valNode));
                }
            } catch (LlmException ex) {
                throw new InvalidUiPatchException(ex.getMessage(), ex);
            }
        }
        return objectMapper.writeValueAsString(base);
    }

    private JsonNode buildDirectStatePatchJson(Map<String, Object> rawDelta) {
        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode statePatch = objectMapper.createObjectNode();
        ObjectNode setObj = objectMapper.createObjectNode();
        ArrayNode unsetArr = objectMapper.createArrayNode();

        for (Map.Entry<String, Object> entry : rawDelta.entrySet()) {
            if (entry.getValue() == null) {
                unsetArr.add(entry.getKey());
            } else {
                setObj.set(entry.getKey(), objectMapper.valueToTree(entry.getValue()));
            }
        }
        if (!setObj.isEmpty()) {
            statePatch.set("set", setObj);
        }
        if (!unsetArr.isEmpty()) {
            statePatch.set("unset", unsetArr);
        }
        root.set("statePatch", statePatch);
        return root;
    }

    private JsonNode buildPatchEnvelopeJson(StatePatchDto statePatch, List<JsonNode> uiPatch) {
        ObjectNode root = objectMapper.createObjectNode();
        if (statePatch != null) {
            root.set("statePatch", objectMapper.valueToTree(statePatch));
        }
        if (uiPatch != null && !uiPatch.isEmpty()) {
            ArrayNode arr = objectMapper.createArrayNode();
            for (JsonNode op : uiPatch) {
                arr.add(op);
            }
            root.set("uiPatch", arr);
        }
        return root;
    }

    private UiPatchEnvelopeResponse toEnvelopeResponse(UiPatchLog log) {
        StatePatchDto statePatch = null;
        if (log.getStatePatch() != null && !log.getStatePatch().isBlank()) {
            statePatch = objectMapper.readValue(log.getStatePatch(), StatePatchDto.class);
        }
        List<JsonNode> uiPatch = null;
        if (log.getUiPatch() != null && !log.getUiPatch().isBlank()) {
            JsonNode arr = objectMapper.readTree(log.getUiPatch());
            if (arr.isArray()) {
                List<JsonNode> list = new ArrayList<>(arr.size());
                for (JsonNode n : arr) {
                    list.add(n);
                }
                uiPatch = List.copyOf(list);
            }
        }
        ChatMessageResponse userMessage = log.getSourceMessageId() != null
                ? messageRepository.findById(log.getSourceMessageId()).map(ChatDtoMapper::toResponse).orElse(null)
                : null;
        return new UiPatchEnvelopeResponse(
                log.getSurfaceMessageId(),
                log.getFromRevision(),
                log.getToRevision(),
                statePatch,
                uiPatch,
                log.getSourceMessageId(),
                userMessage
        );
    }

    private static String validatePrompt(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank() || rawPrompt.contains("\u0000")) {
            throw new InvalidUiActionException("prompt must not be blank or contain null characters");
        }
        String stripped = rawPrompt.strip();
        if (stripped.length() > ChatConstraints.MAX_CONTENT_LENGTH) {
            throw new InvalidUiActionException("prompt exceeds max length");
        }
        return stripped;
    }

    private static String validateOptionalTargetId(String rawTargetId) {
        if (rawTargetId == null || rawTargetId.isBlank()) {
            return null;
        }
        String trimmed = rawTargetId.strip();
        if (!trimmed.matches("^[a-z][a-z0-9_]{0,31}$")) {
            throw new InvalidUiPatchException("Invalid targetId format: " + trimmed);
        }
        return trimmed;
    }

    private record EditPhase1(
            ChatMessage userMessage,
            String compactDocJson,
            String canonicalDocJson,
            String effectiveStateJson,
            Set<String> lockedOnceButtons,
            UiPatchEnvelopeResponse replayEnvelope
    ) {
        UUID userMessageId() {
            return userMessage != null ? userMessage.getId() : null;
        }
    }
}
