package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.entity.A2uiLogStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "A2UI execution and audit log entry")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record A2uiLogResponse(
        UUID id,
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
}
