package com.a2ui.springboot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable audit and execution log for A2UI generation and action calls.
 * Intentionally avoids FK to chat_session so 404/invalid-session calls are still recorded.
 */
@Entity
@Table(
        name = "a2ui_log",
        indexes = {
                @Index(name = "ix_a2ui_log_session_created", columnList = "session_id, created_at DESC"),
                @Index(name = "ix_a2ui_log_created", columnList = "created_at DESC")
        }
)
public class A2uiLog {

    public static final int MAX_ERROR_DETAIL_LENGTH = 500;

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private A2uiLogOperation operation;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 10)
    private A2uiLogStatus status;

    @Column(name = "session_id", updatable = false)
    private UUID sessionId;

    @Column(name = "source_message_id", updatable = false)
    private UUID sourceMessageId;

    @Column(name = "user_message_id", updatable = false)
    private UUID userMessageId;

    @Column(name = "result_message_id", updatable = false)
    private UUID resultMessageId;

    @Column(name = "client_request_id", updatable = false, length = ChatConstraints.MAX_IDEMPOTENCY_KEY_LENGTH)
    private String clientRequestId;

    @Column(name = "phase", updatable = false, length = 16)
    private String phase;

    @Column(name = "error_code", updatable = false, length = 40)
    private String errorCode;

    @Column(name = "error_type", updatable = false, length = 100)
    private String errorType;

    @Column(name = "error_detail", updatable = false, length = MAX_ERROR_DETAIL_LENGTH)
    private String errorDetail;

    @Column(name = "llm_model", updatable = false, length = 100)
    private String llmModel;

    @Column(name = "input_chars", nullable = false, updatable = false)
    private int inputChars;

    @Column(name = "response_chars", updatable = false)
    private Integer responseChars;

    @Column(name = "retry_count", nullable = false, updatable = false)
    private int retryCount;

    @Column(name = "duration_ms", nullable = false, updatable = false)
    private long durationMs;

    @Column(name = "llm_latency_ms", updatable = false)
    private Long llmLatencyMs;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected A2uiLog() {
    }

    public static A2uiLog create(
            A2uiLogOperation operation,
            A2uiLogStatus status,
            UUID sessionId,
            UUID sourceMessageId,
            UUID userMessageId,
            UUID resultMessageId,
            String clientRequestId,
            String phase,
            String errorCode,
            String errorType,
            String errorDetail,
            String llmModel,
            int inputChars,
            Integer responseChars,
            int retryCount,
            long durationMs,
            Long llmLatencyMs,
            Instant createdAt
    ) {
        A2uiLog entry = new A2uiLog();
        entry.operation = Objects.requireNonNull(operation, "operation must not be null");
        entry.status = Objects.requireNonNull(status, "status must not be null");
        entry.sessionId = sessionId;
        entry.sourceMessageId = sourceMessageId;
        entry.userMessageId = userMessageId;
        entry.resultMessageId = resultMessageId;
        entry.clientRequestId = clientRequestId;
        entry.phase = phase;
        entry.errorCode = errorCode;
        entry.errorType = errorType;
        entry.errorDetail = errorDetail;
        entry.llmModel = llmModel;
        entry.inputChars = Math.max(0, inputChars);
        entry.responseChars = responseChars;
        entry.retryCount = Math.max(0, retryCount);
        entry.durationMs = Math.max(0L, durationMs);
        entry.llmLatencyMs = llmLatencyMs;
        entry.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
        return entry;
    }

    public UUID getId() {
        return id;
    }

    public A2uiLogOperation getOperation() {
        return operation;
    }

    public A2uiLogStatus getStatus() {
        return status;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public UUID getSourceMessageId() {
        return sourceMessageId;
    }

    public UUID getUserMessageId() {
        return userMessageId;
    }

    public UUID getResultMessageId() {
        return resultMessageId;
    }

    public String getClientRequestId() {
        return clientRequestId;
    }

    public String getPhase() {
        return phase;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getErrorType() {
        return errorType;
    }

    public String getErrorDetail() {
        return errorDetail;
    }

    public String getLlmModel() {
        return llmModel;
    }

    public int getInputChars() {
        return inputChars;
    }

    public Integer getResponseChars() {
        return responseChars;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public Long getLlmLatencyMs() {
        return llmLatencyMs;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
