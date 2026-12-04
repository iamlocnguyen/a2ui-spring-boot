package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.A2uiLogResponse;
import com.a2ui.springboot.entity.A2uiLog;
import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.entity.A2uiLogStatus;
import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.repository.A2uiLogRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Records A2UI execution logs in an independent REQUIRES_NEW transaction and structured SLF4J output.
 */
@Service
public class A2uiLogService {

    private static final Logger log = LoggerFactory.getLogger(A2uiLogService.class);
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._-]+");
    private static final Pattern OPENAI_KEY_PATTERN = Pattern.compile("sk-[A-Za-z0-9_-]{8,}");
    private static final Pattern GOOGLE_KEY_PATTERN = Pattern.compile("AIza[0-9A-Za-z_-]{8,}");

    private final A2uiLogRepository logRepository;
    private final ChatSessionRepository sessionRepository;
    private final TransactionTemplate logTx;
    private final Clock clock;
    private final LlmClientConfig llmConfig;

    public A2uiLogService(
            A2uiLogRepository logRepository,
            ChatSessionRepository sessionRepository,
            PlatformTransactionManager transactionManager,
            Clock clock,
            LlmClientConfig llmConfig
    ) {
        this.logRepository = logRepository;
        this.sessionRepository = sessionRepository;
        this.clock = clock;
        this.llmConfig = llmConfig;

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(3);
        this.logTx = tx;
    }

    public <T> T run(
            A2uiLogOperation operation,
            UUID sessionId,
            UUID sourceMessageId,
            String clientRequestId,
            int inputChars,
            Function<A2uiLogScope, T> action
    ) {
        A2uiLogScope scope = new A2uiLogScope();
        if ((operation == A2uiLogOperation.GENERATE_UI
                || operation == A2uiLogOperation.EDIT_UI
                || operation == A2uiLogOperation.UPDATE_STATE)
                && llmConfig != null && llmConfig.model() != null
                && !llmConfig.model().isBlank()) {
            scope.llmModel(llmConfig.model().strip());
        }
        Instant startedAt = clock.instant();
        long startNanos = System.nanoTime();
        try {
            T result = action.apply(scope);
            safeRecord(
                    operation,
                    A2uiLogStatus.SUCCESS,
                    sessionId,
                    sourceMessageId,
                    clientRequestId,
                    inputChars,
                    scope,
                    null,
                    startedAt,
                    startNanos
            );
            return result;
        } catch (RuntimeException | Error ex) {
            safeRecord(
                    operation,
                    A2uiLogStatus.FAILED,
                    sessionId,
                    sourceMessageId,
                    clientRequestId,
                    inputChars,
                    scope,
                    ex,
                    startedAt,
                    startNanos
            );
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public Page<A2uiLogResponse> listBySession(UUID sessionId, Pageable pageable) {
        if (!sessionRepository.existsById(sessionId)) {
            throw new ChatSessionNotFoundException(sessionId);
        }
        return logRepository.findBySessionIdOrderByCreatedAtDescIdDesc(sessionId, pageable)
                .map(ChatDtoMapper::toResponse);
    }

    @Transactional(readOnly = true)
    public Page<A2uiLogResponse> listAll(Pageable pageable) {
        return logRepository.findAllByOrderByCreatedAtDescIdDesc(pageable)
                .map(ChatDtoMapper::toResponse);
    }

    private void safeRecord(
            A2uiLogOperation operation,
            A2uiLogStatus status,
            UUID sessionId,
            UUID sourceMessageId,
            String clientRequestId,
            int inputChars,
            A2uiLogScope scope,
            Throwable error,
            Instant startedAt,
            long startNanos
    ) {
        long durationMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        String errorCode = error == null ? null : classifyErrorCode(error);
        String errorType = error == null ? null : truncate(error.getClass().getSimpleName(), 100);
        String errorDetail = error == null ? null : sanitizeErrorDetail(error.getMessage());
        String safeClientKey = sanitizeClientKey(clientRequestId);

        A2uiLog entry = A2uiLog.create(
                operation,
                status,
                sessionId,
                sourceMessageId,
                scope.getUserMessageId(),
                scope.getResultMessageId(),
                safeClientKey,
                truncate(scope.getPhase(), 16),
                truncate(errorCode, 40),
                errorType,
                errorDetail,
                truncate(scope.getLlmModel(), 100),
                inputChars,
                scope.getResponseChars(),
                scope.getRetryCount(),
                durationMs,
                scope.getLlmLatencyMs(),
                startedAt
        );

        try {
            logTx.executeWithoutResult(txStatus -> logRepository.save(entry));
        } catch (RuntimeException persistEx) {
            log.error(
                    "a2ui.log.persist_failed operation={} errorType={}",
                    operation,
                    persistEx.getClass().getSimpleName()
            );
        }

        if (status == A2uiLogStatus.SUCCESS) {
            log.info(
                    "a2ui.audit op={} status=SUCCESS sessionId={} phase={} model={} durationMs={} llmLatencyMs={} retryCount={}",
                    operation,
                    sessionId,
                    entry.getPhase(),
                    entry.getLlmModel(),
                    durationMs,
                    entry.getLlmLatencyMs(),
                    entry.getRetryCount()
            );
        } else {
            log.warn(
                    "a2ui.audit op={} status=FAILED sessionId={} phase={} errorCode={} errorType={} durationMs={} llmLatencyMs={} retryCount={}",
                    operation,
                    sessionId,
                    entry.getPhase(),
                    entry.getErrorCode(),
                    entry.getErrorType(),
                    durationMs,
                    entry.getLlmLatencyMs(),
                    entry.getRetryCount()
            );
        }
    }

    static String classifyErrorCode(Throwable error) {
        if (error instanceof LlmException llmEx) {
            return "LLM_" + llmEx.getErrorCode().name();
        }
        if (error instanceof ChatSessionAlreadyClosedException) {
            return "SESSION_CLOSED";
        }
        if (error instanceof ChatSessionNotFoundException) {
            return "SESSION_NOT_FOUND";
        }
        if (error instanceof UiMessageNotFoundException) {
            return "UI_MESSAGE_NOT_FOUND";
        }
        if (error instanceof UiGenerationInFlightException) {
            return "GENERATION_IN_PROGRESS";
        }
        if (error instanceof UiActionAlreadySubmittedException) {
            return "ALREADY_SUBMITTED";
        }
        if (error instanceof SurfaceRevisionConflictException) {
            return "SURFACE_REVISION_CONFLICT";
        }
        if (error instanceof UiActionTargetGoneException) {
            return "ACTION_TARGET_GONE";
        }
        if (error instanceof InvalidUiPatchException) {
            return "INVALID_UI_PATCH";
        }
        if (error instanceof InvalidUiActionException) {
            return "INVALID_UI_REQUEST";
        }
        if (error instanceof LocalRateLimitException) {
            return "RATE_LIMITED";
        }
        return "UNEXPECTED";
    }

    String sanitizeErrorDetail(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String sanitized = raw.replace('\r', ' ').replace('\n', ' ').replace('\u0000', ' ').strip();
        if (llmConfig != null && llmConfig.apiKey() != null && !llmConfig.apiKey().isBlank()) {
            sanitized = sanitized.replace(llmConfig.apiKey().strip(), "***");
        }
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("Bearer ***");
        sanitized = OPENAI_KEY_PATTERN.matcher(sanitized).replaceAll("sk-***");
        sanitized = GOOGLE_KEY_PATTERN.matcher(sanitized).replaceAll("AIza***");
        return truncate(sanitized, A2uiLog.MAX_ERROR_DETAIL_LENGTH);
    }

    private static String sanitizeClientKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').replace('\u0000', ' ').strip();
        return truncate(cleaned, ChatConstraints.MAX_IDEMPOTENCY_KEY_LENGTH);
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return null;
        }
        return value.length() > maxLen ? value.substring(0, maxLen) : value;
    }
}
