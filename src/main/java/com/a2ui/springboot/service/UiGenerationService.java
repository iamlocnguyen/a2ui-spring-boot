package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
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
 * Orchestrates 3-phase UI generation: commit USER prompt, call LLM outside DB TX, commit ASSISTANT UI.
 */
@Service
public class UiGenerationService {

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final int MAX_CONCURRENT_GENERATIONS = 4;

    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final UiSurfaceRepository surfaceRepository;
    private final TransactionTemplate transactionTemplate;
    private final LlmClient llmClient;
    private final A2uiValidator validator;
    private final ObjectMapper objectMapper;
    private final Clock clock;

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
        this(sessionRepository, messageRepository, null, transactionTemplate, llmClient, validator, objectMapper, clock);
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
            Clock clock
    ) {
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.surfaceRepository = surfaceRepository;
        this.transactionTemplate = transactionTemplate;
        this.llmClient = llmClient;
        this.validator = validator;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public GenerateUiResponse generate(UUID sessionId, String rawPrompt, String rawIdempotencyKey) {
        return generate(sessionId, rawPrompt, rawIdempotencyKey, new A2uiLogScope());
    }

    public GenerateUiResponse generate(
            UUID sessionId,
            String rawPrompt,
            String rawIdempotencyKey,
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

            if (!globalPermits.tryAcquire()) {
                scope.phase("LLM");
                throw new LocalRateLimitException("Too many concurrent UI generations", 5);
            }

            String compactPayload;
            long llmStart = System.nanoTime();
            try {
                scope.phase("LLM");
                compactPayload = callLlmWithSingleRepair(phase1.recentContext(), prompt, scope);
            } finally {
                scope.llmLatencyMs(Math.max(0L, (System.nanoTime() - llmStart) / 1_000_000L));
                globalPermits.release();
            }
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
                        List.of(),
                        new GenerateUiResponse(
                                ChatDtoMapper.toResponse(userMsg),
                                ChatDtoMapper.toResponse(existingAssistant.get())
                        )
                );
            }
            return new Phase1Result(userMsg, loadRecentContext(sessionId), null);
        }

        List<String> context = loadRecentContext(sessionId);
        ChatMessage userMsg = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, prompt, clock.instant(), idempotencyKey)
        );
        return new Phase1Result(userMsg, context, null);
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

    private String callLlmWithSingleRepair(List<String> context, String prompt, A2uiLogScope scope) {
        try {
            JsonNode first = llmClient.generateA2ui(context, prompt, null);
            return validator.validateAndCompact(first);
        } catch (LlmException firstEx) {
            if (firstEx.getErrorCode() != ErrorCode.INVALID_OUTPUT) {
                throw firstEx;
            }
            scope.retryCount(1);
            JsonNode repaired = llmClient.generateA2ui(context, prompt, firstEx.getMessage());
            return validator.validateAndCompact(repaired);
        }
    }

    static String validateIdempotencyKey(String rawKey) {
        if (rawKey == null || !IDEMPOTENCY_KEY_PATTERN.matcher(rawKey.trim()).matches()) {
            throw new InvalidUiActionException("Missing or invalid Idempotency-Key header");
        }
        return rawKey.trim();
    }

    private record Phase1Result(
            ChatMessage userMessage,
            List<String> recentContext,
            GenerateUiResponse replayResponse
    ) {
    }
}
