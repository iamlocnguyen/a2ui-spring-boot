package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.QuerySpec;
import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.SqlQueryRecord;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.A2uiResponseClassifier.Classification;
import com.a2ui.springboot.service.A2uiResponseClassifier.Kind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import com.a2ui.springboot.dto.WriteSpec;
import com.a2ui.springboot.entity.SqlWriteActionRecord;
import com.a2ui.springboot.repository.SqlWriteActionRecordRepository;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import com.a2ui.springboot.service.SqlWriteGuard.ValidatedWrite;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Orchestrates 3-phase UI generation with live DB schema grounding and 2-step LLM composition.
 */
@Service
public class UiGenerationService {

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final int MAX_CONCURRENT_GENERATIONS = 4;
    private static final Duration TOTAL_GENERATION_BUDGET = Duration.ofSeconds(45);
    private static final Duration PER_LLM_CALL_CAP = Duration.ofSeconds(25);

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final TransactionTemplate transactionTemplate;
    private final LlmClient llmClient;
    private final A2uiValidator validator;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SqlExecutionService sqlExecutionService;
    private final SqlViewAssembler sqlViewAssembler;
    private final SqlQueryRecordRepository sqlQueryRecordRepository;
    private final SchemaIntrospectionService schemaIntrospectionService;
    private final A2uiPromptBuilder promptBuilder;
    private final UserDatabaseRegistry userDatabaseRegistry;
    private final SqlWriteActionRecordRepository sqlWriteActionRecordRepository;
    private final A2uiResponseClassifier classifier = new A2uiResponseClassifier();

    private final ConcurrentHashMap<UUID, Boolean> inFlightBySession = new ConcurrentHashMap<>();
    private final Semaphore globalPermits = new Semaphore(MAX_CONCURRENT_GENERATIONS);

    public UiGenerationService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(
                sessionRepository, messageRepository, null, transactionTemplate,
                llmClient, validator, objectMapper, clock, null, null, null, null, null
        );
    }

    public UiGenerationService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this(
                sessionRepository, messageRepository, surfaceRepository, transactionTemplate,
                llmClient, validator, objectMapper, clock, null, null, null, null, null
        );
    }

    public UiGenerationService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            SqlQueryRecordRepository sqlQueryRecordRepository
    ) {
        this(
                sessionRepository, messageRepository, surfaceRepository, transactionTemplate,
                llmClient, validator, objectMapper, clock,
                sqlExecutionService, sqlViewAssembler, sqlQueryRecordRepository, null, null
        );
    }

    public UiGenerationService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SchemaIntrospectionService schemaIntrospectionService,
            A2uiPromptBuilder promptBuilder
    ) {
        this(
                sessionRepository, messageRepository, surfaceRepository, transactionTemplate,
                llmClient, validator, objectMapper, clock, sqlExecutionService, sqlViewAssembler,
                sqlQueryRecordRepository, schemaIntrospectionService, promptBuilder, null
        );
    }

    public UiGenerationService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SchemaIntrospectionService schemaIntrospectionService,
            A2uiPromptBuilder promptBuilder,
            UserDatabaseRegistry userDatabaseRegistry
    ) {
        this(
                sessionRepository, messageRepository, surfaceRepository, transactionTemplate,
                llmClient, validator, objectMapper, clock, sqlExecutionService, sqlViewAssembler,
                sqlQueryRecordRepository, schemaIntrospectionService, promptBuilder, userDatabaseRegistry, null
        );
    }

    @Autowired
    public UiGenerationService(
            ChatSessionRepository sessionRepository,
            ChatMessageRepository messageRepository,
            UiSurfaceRepository surfaceRepository,
            TransactionTemplate transactionTemplate,
            LlmClient llmClient,
            A2uiValidator validator,
            ObjectMapper objectMapper,
            Clock clock,
            SqlExecutionService sqlExecutionService,
            SqlViewAssembler sqlViewAssembler,
            SqlQueryRecordRepository sqlQueryRecordRepository,
            SchemaIntrospectionService schemaIntrospectionService,
            A2uiPromptBuilder promptBuilder,
            @Autowired(required = false) UserDatabaseRegistry userDatabaseRegistry,
            @Autowired(required = false) SqlWriteActionRecordRepository sqlWriteActionRecordRepository
    ) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.transactionTemplate = transactionTemplate;
        this.llmClient = llmClient;
        this.validator = validator;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.sqlExecutionService = sqlExecutionService;
        this.sqlViewAssembler = sqlViewAssembler;
        this.sqlQueryRecordRepository = sqlQueryRecordRepository;
        this.schemaIntrospectionService = schemaIntrospectionService;
        this.promptBuilder = promptBuilder != null ? promptBuilder : new A2uiPromptBuilder(validator.catalog());
        this.userDatabaseRegistry = userDatabaseRegistry;
        this.sqlWriteActionRecordRepository = sqlWriteActionRecordRepository;
    }

    public GenerateUiResponse generate(UUID sessionId, String rawPrompt, String rawIdempotencyKey) {
        return generate(sessionId, rawPrompt, rawIdempotencyKey, null, new A2uiLogScope());
    }

    public GenerateUiResponse generate(
            UUID sessionId,
            String rawPrompt,
            String rawIdempotencyKey,
            A2uiLogScope scope
    ) {
        return generate(sessionId, rawPrompt, rawIdempotencyKey, null, scope);
    }

    public GenerateUiResponse generate(
            UUID sessionId,
            String rawPrompt,
            String rawIdempotencyKey,
            String llmId,
            A2uiLogScope scope
    ) {
        scope.phase("VALIDATE");
        String idempotencyKey = validateIdempotencyKey(rawIdempotencyKey);
        if (rawPrompt == null || rawPrompt.isBlank() || rawPrompt.contains("\u0000")) {
            throw new InvalidUiActionException("prompt must not be blank or contain null characters");
        }
        String prompt = rawPrompt.strip();
        if (prompt.length() > ChatConstraints.MAX_CONTENT_LENGTH) {
            throw new InvalidUiActionException("prompt exceeds max length");
        }

        if (inFlightBySession.putIfAbsent(sessionId, Boolean.TRUE) != null) {
            throw new UiGenerationInFlightException("A UI generation is already in progress for this session");
        }

        try {
            scope.phase("TX1");
            Phase1Result phase1 = transactionTemplate.execute(status -> executePhase1(sessionId, prompt, idempotencyKey));
            if (phase1 == null) {
                throw new IllegalStateException("Phase 1 transaction returned null");
            }
            scope.userMessageId(phase1.userMessage().getId());
            if (phase1.replayResponse() != null) {
                scope.resultMessageId(phase1.replayResponse().assistantMessage().id());
                return phase1.replayResponse();
            }

            if (!llmClient.isConfigured()) {
                scope.phase("LLM");
                throw new LlmException(ErrorCode.NOT_CONFIGURED, "LLM service is not configured");
            }
            String resolvedModel = llmClient.resolveModelName(llmId);
            if (resolvedModel != null && !resolvedModel.isBlank()) {
                scope.llmModel(resolvedModel);
            }

            if (!globalPermits.tryAcquire()) {
                scope.phase("LLM");
                throw new LocalRateLimitException("Too many concurrent UI generations", 5);
            }

            GeneratedSurfaceResult generated;
            long llmStart = System.nanoTime();
            try {
                scope.phase("LLM");
                generated = schemaIntrospectionService == null
                        ? callLegacySingleStep(phase1.recentContext(), prompt, scope)
                        : callGroundedPipeline(phase1.recentContext(), prompt, llmId, phase1.dbKey(), scope);
            } finally {
                scope.llmLatencyMs(Math.max(0L, (System.nanoTime() - llmStart) / 1_000_000L));
                globalPermits.release();
            }

            String compactPayload = generated.compactPayload();
            scope.responseChars(compactPayload.length());

            JsonNode compactNode = objectMapper.readTree(compactPayload);
            String fallbackText = validator.extractFallbackText(compactNode);
            JsonNode canonicalNode = validator.toCanonicalObject(compactNode);
            A2uiNodeIds.backfillContainerIds(canonicalNode, validator.catalog());
            String canonicalDocJson = validator.validateAndCanonicalize(canonicalNode);
            JsonNode surfaceCompactNode = objectMapper.readTree(validator.validateAndCompact(canonicalNode));
            Map<String, Object> initialState = validator.extractInitialState(canonicalNode);
            String initialStateJson = objectMapper.writeValueAsString(initialState);

            scope.phase("TX2");
            return transactionTemplate.execute(status -> {
                ChatSession session = sessionRepository.findById(sessionId)
                        .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
                session.assertOpen();

                Instant now = clock.instant();
                ChatMessage assistantMsg = messageRepository.saveAndFlush(
                        ChatMessage.createUiMessage(
                                session,
                                fallbackText,
                                compactPayload,
                                now,
                                phase1.userMessage().getId()
                        )
                );
                if (surfaceRepository != null) {
                    surfaceRepository.saveAndFlush(
                            UiSurface.createInitial(
                                    assistantMsg.getId(),
                                    sessionId,
                                    canonicalDocJson,
                                    initialStateJson,
                                    now
                            )
                    );
                }
                if (sqlQueryRecordRepository != null && !generated.queries().isEmpty()) {
                    for (QuerySpec spec : generated.queries()) {
                        sqlQueryRecordRepository.saveAndFlush(
                                SqlQueryRecord.create(
                                        assistantMsg.getId(),
                                        spec.id(),
                                        sessionId,
                                        spec.sql(),
                                        fallbackText,
                                        now,
                                        phase1.dbKey()
                                )
                        );
                    }
                }
                if (sqlWriteActionRecordRepository != null && !generated.writes().isEmpty()) {
                    for (Map.Entry<String, ValidatedWrite> entry : generated.writes().entrySet()) {
                        ValidatedWrite vw = entry.getValue();
                        sqlWriteActionRecordRepository.saveAndFlush(
                                SqlWriteActionRecord.create(
                                        assistantMsg.getId(),
                                        entry.getKey(),
                                        sessionId,
                                        phase1.dbKey(),
                                        vw.normalizedSql(),
                                        vw.paramNames(),
                                        now
                                )
                        );
                    }
                }
                scope.resultMessageId(assistantMsg.getId());
                return new GenerateUiResponse(
                        ChatDtoMapper.toResponse(phase1.userMessage()),
                        ChatDtoMapper.toUiResponse(assistantMsg, surfaceCompactNode, 0L, initialState)
                );
            });
        } finally {
            inFlightBySession.remove(sessionId);
        }
    }

    private GeneratedSurfaceResult callLegacySingleStep(
            List<String> context,
            String prompt,
            A2uiLogScope scope
    ) {
        try {
            JsonNode first = llmClient.generateA2ui(context, prompt, null);
            return new GeneratedSurfaceResult(validator.validateAndCompact(first), List.of());
        } catch (LlmException firstEx) {
            if (firstEx.getErrorCode() != ErrorCode.INVALID_OUTPUT) {
                throw firstEx;
            }
            scope.retryCount(1);
            JsonNode repaired = llmClient.generateA2ui(context, prompt, firstEx.getMessage());
            return new GeneratedSurfaceResult(validator.validateAndCompact(repaired), List.of());
        }
    }

    private GeneratedSurfaceResult callGroundedPipeline(
            List<String> context,
            String prompt,
            String llmId,
            String dbKey,
            A2uiLogScope scope
    ) {
        PromptMode mode = llmClient.promptModeFor(llmId);
        if (mode == PromptMode.MINIMAL) {
            return callMinimalSingleStep(context, prompt, llmId, scope);
        }

        GenerationBudget budget = new GenerationBudget(clock, TOTAL_GENERATION_BUDGET);
        SchemaSnapshot schema = (dbKey == null || dbKey.isBlank() || UserDatabaseRegistry.DEFAULT_KEY.equals(dbKey))
                ? schemaIntrospectionService.getSnapshot()
                : schemaIntrospectionService.getSnapshot(dbKey);
        String schemaSummary = schemaIntrospectionService.formatForPrompt(schema, prompt);

        String step1Repair = null;
        Map<String, SqlResultSet> executedResults = null;
        List<QuerySpec> normalizedQueries = List.of();
        Map<String, ValidatedWrite> validatedWrites = Map.of();

        // Step 1: Plan / direct UI (at most 1 initial + 1 shared repair)
        for (int attempt = 0; attempt < 2; attempt++) {
            budget.beforeLlmCall();
            Duration callTimeout = budget.nextCallTimeout(PER_LLM_CALL_CAP);
            String sysPrompt = promptBuilder.buildCompactPrompt(schema, schemaSummary, step1Repair);
            String usrPrompt = promptBuilder.buildUserPrompt(context, prompt, PromptMode.COMPACT, step1Repair);
            JsonNode raw;
            try {
                raw = llmClient.generateWithPrompts(sysPrompt, usrPrompt, callTimeout, llmId);
            } catch (LlmException ex) {
                if (ex.getErrorCode() == ErrorCode.INVALID_OUTPUT && budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step1Repair = "FIX: [MALFORMED_JSON -> return ONLY one minified valid JSON object, no markdown]";
                    continue;
                }
                throw ex;
            }

            Classification cls = classifier.classify(raw);
            if (cls.kind() == Kind.UI) {
                try {
                    String compact = SlotHydrator.validateSkeletonAndHydrate(
                            raw, Map.of(), objectMapper, sqlViewAssembler, validator
                    );
                    return new GeneratedSurfaceResult(compact, List.of(), Map.of());
                } catch (LlmException ex) {
                    if (ex.getErrorCode() == ErrorCode.INVALID_OUTPUT && budget.tryConsumeRepair()) {
                        scope.retryCount(budget.repairsUsed());
                        step1Repair = ex.getMessage();
                        continue;
                    }
                    throw ex;
                }
            }

            if (cls.kind() == Kind.INVALID) {
                if (budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step1Repair = cls.errorHint();
                    continue;
                }
                throw new LlmException(ErrorCode.INVALID_OUTPUT, cls.errorHint());
            }

            // DATA_REQUEST
            if (schema.isEmpty()) {
                String msg = "FIX: [NO_SCHEMA_AVAILABLE -> generate UI primitives directly without queries]";
                if (budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step1Repair = msg;
                    continue;
                }
                throw new LlmException(ErrorCode.INVALID_OUTPUT, msg);
            }
            if (sqlExecutionService == null || sqlViewAssembler == null) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "SQL execution is not enabled");
            }

            try {
                List<QuerySpec> validated = validateAllQueriesAtomically(cls.queries());
                Map<String, ValidatedWrite> writesMap = validateAllWritesAtomically(cls.writes(), schema);
                Map<String, SqlResultSet> results = Map.of();
                if (!validated.isEmpty()) {
                    results = executeAllQueries(validated, dbKey);
                    budget.beforeFetch();
                }
                normalizedQueries = validated;
                validatedWrites = writesMap;
                executedResults = results;
                break;
            } catch (InvalidSqlQueryException | SqlTimeoutException ex) {
                if (budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step1Repair = "FIX: [SQL_ERROR -> " + ex.getMessage() + "]";
                    continue;
                }
                throw new LlmException(ErrorCode.INVALID_OUTPUT, ex.getMessage(), null, ex);
            }
        }

        if (executedResults == null) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM failed to produce valid UI or SQL request");
        }

        // Step 2: Compose UI around grounded SQL results (no DATA_REQUEST allowed)
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String composeSystem = promptBuilder.buildComposeSystemPrompt();
        String step2Repair = null;

        for (int attempt = 0; attempt < 2; attempt++) {
            budget.beforeLlmCall();
            Duration callTimeout = budget.nextCallTimeout(PER_LLM_CALL_CAP);
            String composeUser = promptBuilder.buildComposeUserPrompt(
                    prompt, executedResults, validatedWrites, nonce, objectMapper, step2Repair
            );
            JsonNode raw;
            try {
                raw = llmClient.generateWithPrompts(composeSystem, composeUser, callTimeout, llmId);
            } catch (LlmException ex) {
                if (ex.getErrorCode() == ErrorCode.INVALID_OUTPUT && budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step2Repair = "FIX: [MALFORMED_JSON -> return ONLY one minified valid compact v:1 JSON object, no markdown]";
                    continue;
                }
                throw ex;
            }
            Classification cls = classifier.classify(raw);
            if (cls.kind() != Kind.UI) {
                String hint = cls.kind() == Kind.DATA_REQUEST
                        ? "FIX: [STEP2_MUST_RETURN_UI -> return {\"v\":1,\"r\":...} only, never queries]"
                        : cls.errorHint();
                if (budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step2Repair = hint;
                    continue;
                }
                throw new LlmException(ErrorCode.INVALID_OUTPUT, hint);
            }

            try {
                String compact = SlotHydrator.validateSkeletonAndHydrate(
                        raw, executedResults, objectMapper, sqlViewAssembler, validator
                );
                return new GeneratedSurfaceResult(compact, normalizedQueries, validatedWrites);
            } catch (LlmException ex) {
                if (ex.getErrorCode() == ErrorCode.INVALID_OUTPUT && budget.tryConsumeRepair()) {
                    scope.retryCount(budget.repairsUsed());
                    step2Repair = ex.getMessage();
                    continue;
                }
                throw ex;
            }
        }

        throw new LlmException(ErrorCode.INVALID_OUTPUT, "LLM failed to compose valid grounded UI");
    }

    private GeneratedSurfaceResult callMinimalSingleStep(
            List<String> context,
            String prompt,
            String llmId,
            A2uiLogScope scope
    ) {
        String sys = promptBuilder.buildSystemPrompt(PromptMode.MINIMAL);
        Duration timeout = Duration.ofSeconds(45);
        try {
            JsonNode first = llmClient.generateWithPrompts(
                    sys, promptBuilder.buildUserPrompt(context, prompt, PromptMode.MINIMAL, null), timeout, llmId
            );
            return new GeneratedSurfaceResult(validator.validateAndCompact(first), List.of());
        } catch (LlmException firstEx) {
            if (firstEx.getErrorCode() != ErrorCode.INVALID_OUTPUT) {
                throw firstEx;
            }
            scope.retryCount(1);
            JsonNode repaired = llmClient.generateWithPrompts(
                    sys, promptBuilder.buildUserPrompt(context, prompt, PromptMode.MINIMAL, firstEx.getMessage()),
                    timeout, llmId
            );
            return new GeneratedSurfaceResult(validator.validateAndCompact(repaired), List.of());
        }
    }

    private static List<QuerySpec> validateAllQueriesAtomically(List<QuerySpec> rawSpecs) {
        if (rawSpecs == null || rawSpecs.isEmpty()) {
            return List.of();
        }
        List<QuerySpec> out = new ArrayList<>(rawSpecs.size());
        for (QuerySpec spec : rawSpecs) {
            String normalized = SqlReadOnlyGuard.validateReadOnlySelect(spec.sql());
            out.add(new QuerySpec(spec.id(), normalized));
        }
        return List.copyOf(out);
    }

    private static Map<String, ValidatedWrite> validateAllWritesAtomically(
            List<WriteSpec> rawWrites,
            SchemaSnapshot schema
    ) {
        if (rawWrites == null || rawWrites.isEmpty()) {
            return Map.of();
        }
        Map<String, ValidatedWrite> out = new LinkedHashMap<>();
        for (WriteSpec spec : rawWrites) {
            out.put(spec.id(), SqlWriteGuard.validateWriteDml(spec.sql(), schema));
        }
        return Map.copyOf(out);
    }

    private Map<String, SqlResultSet> executeAllQueries(List<QuerySpec> specs, String dbKey) {
        UserDatabaseRegistry.UserDatabase targetDb =
                (userDatabaseRegistry != null && dbKey != null && !UserDatabaseRegistry.DEFAULT_KEY.equals(dbKey))
                        ? userDatabaseRegistry.require(dbKey)
                        : null;
        Map<String, SqlResultSet> out = new LinkedHashMap<>();
        for (QuerySpec spec : specs) {
            SqlResultSet rs = targetDb == null
                    ? sqlExecutionService.executeReadOnly(spec.sql())
                    : sqlExecutionService.executeReadOnly(spec.sql(), targetDb);
            out.put(spec.id(), rs);
        }
        return out;
    }

    private Phase1Result executePhase1(UUID sessionId, String prompt, String idempotencyKey) {
        ChatSession session = sessionRepository.findById(sessionId)
                .orElseThrow(() -> new ChatSessionNotFoundException(sessionId));
        session.assertOpen();

        Optional<ChatMessage> existingUser = messageRepository.findBySession_IdAndClientRequestId(
                sessionId,
                idempotencyKey
        );
        if (existingUser.isPresent()) {
            ChatMessage userMsg = existingUser.get();
            Optional<ChatMessage> existingAssistant = messageRepository
                    .findFirstBySession_IdAndSourceMessageIdAndSender(
                            sessionId,
                            userMsg.getId(),
                            ChatMessageSender.ASSISTANT
                    );
            if (existingAssistant.isPresent()) {
                return new Phase1Result(
                        userMsg,
                        session.getDbKey(),
                        List.of(),
                        new GenerateUiResponse(
                                ChatDtoMapper.toResponse(userMsg),
                                ChatDtoMapper.toResponse(existingAssistant.get())
                        )
                );
            }
            return new Phase1Result(userMsg, session.getDbKey(), loadRecentContext(sessionId), null);
        }

        List<String> context = loadRecentContext(sessionId);
        ChatMessage userMsg = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, prompt, clock.instant(), idempotencyKey)
        );
        return new Phase1Result(userMsg, session.getDbKey(), context, null);
    }

    private List<String> loadRecentContext(UUID sessionId) {
        List<ChatMessage> recentDesc = messageRepository.findTop10BySession_IdOrderByCreatedAtDescIdDesc(sessionId);
        List<String> lines = new ArrayList<>(recentDesc.size());
        List<ChatMessage> chronological = new ArrayList<>(recentDesc);
        Collections.reverse(chronological);
        for (ChatMessage msg : chronological) {
            String prefix = msg.getSender().name() + " (" + msg.getKind().name() + "): ";
            if (msg.getPayload() != null && !msg.getPayload().isBlank() && msg.getKind().name().equals("UI")) {
                String compactUi = validator.compactForContext(msg.getPayload());
                lines.add(prefix + (compactUi != null ? compactUi : msg.getContent()));
            } else {
                lines.add(prefix + msg.getContent());
            }
        }
        return lines;
    }

    static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || !IDEMPOTENCY_KEY_PATTERN.matcher(rawKey.trim()).matches()) {
            throw new InvalidUiActionException("Missing or invalid Idempotency-Key header");
        }
        return rawKey.trim();
    }

    private record GeneratedSurfaceResult(
            String compactPayload,
            List<QuerySpec> queries,
            Map<String, ValidatedWrite> writes
    ) {
        GeneratedSurfaceResult(String compactPayload, List<QuerySpec> queries) {
            this(compactPayload, queries, Map.of());
        }
    }

    private record Phase1Result(
            ChatMessage userMessage,
            String dbKey,
            List<String> recentContext,
            GenerateUiResponse replayResponse
    ) {
    }
}
