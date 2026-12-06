package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.A2uiLogResponse;
import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse;
import com.a2ui.springboot.entity.A2uiLog;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatSession;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Maps persistence entities to transport DTOs at the service boundary so dto contracts stay entity-free.
 */
public final class ChatDtoMapper {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ChatDtoMapper() {
    }

    public static ChatSessionResponse toResponse(ChatSession session) {
        Objects.requireNonNull(session, "session must not be null");
        return new ChatSessionResponse(
                session.getId(),
                session.getTitle(),
                session.getStatus(),
                session.getCreatedAt(),
                session.getUpdatedAt(),
                session.getClosedAt(),
                session.getDbKey() != null ? session.getDbKey() : "dev"
        );
    }

    public static ChatMessageResponse toResponse(ChatMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        JsonNode uiPayload = null;
        if (message.getPayload() != null && !message.getPayload().isBlank()) {
            try {
                uiPayload = MAPPER.readTree(message.getPayload());
            } catch (Exception ignored) {
                uiPayload = null;
            }
        }
        return new ChatMessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getSender(),
                message.getContent(),
                message.getCreatedAt(),
                message.getKind() != null ? message.getKind() : ChatMessageKind.TEXT,
                message.getSourceMessageId(),
                uiPayload
        );
    }

    public static ChatMessageResponse toUiResponse(
            ChatMessage message,
            JsonNode compactDocument,
            Long surfaceRevision,
            Map<String, Object> surfaceState
    ) {
        Objects.requireNonNull(message, "message must not be null");
        return new ChatMessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getSender(),
                message.getContent(),
                message.getCreatedAt(),
                message.getKind() != null ? message.getKind() : ChatMessageKind.UI,
                message.getSourceMessageId(),
                compactDocument,
                surfaceRevision,
                surfaceState,
                null
        );
    }

    public static ChatMessageResponse toActionResponse(
            ChatMessage message,
            Long surfaceRevision,
            UiPatchEnvelopeResponse patch
    ) {
        Objects.requireNonNull(message, "message must not be null");
        JsonNode actionPayload = null;
        if (message.getPayload() != null && !message.getPayload().isBlank()) {
            try {
                actionPayload = MAPPER.readTree(message.getPayload());
            } catch (Exception ignored) {
                actionPayload = null;
            }
        }
        return new ChatMessageResponse(
                message.getId(),
                message.getSessionId(),
                message.getSender(),
                message.getContent(),
                message.getCreatedAt(),
                message.getKind() != null ? message.getKind() : ChatMessageKind.ACTION,
                message.getSourceMessageId(),
                actionPayload,
                surfaceRevision,
                null,
                patch
        );
    }

    public static A2uiLogResponse toResponse(A2uiLog entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        return new A2uiLogResponse(
                entry.getId(),
                entry.getOperation(),
                entry.getStatus(),
                entry.getSessionId(),
                entry.getSourceMessageId(),
                entry.getUserMessageId(),
                entry.getResultMessageId(),
                entry.getClientRequestId(),
                entry.getPhase(),
                entry.getErrorCode(),
                entry.getErrorType(),
                entry.getErrorDetail(),
                entry.getLlmModel(),
                entry.getInputChars(),
                entry.getResponseChars(),
                entry.getRetryCount(),
                entry.getDurationMs(),
                entry.getLlmLatencyMs(),
                entry.getCreatedAt()
        );
    }
}
