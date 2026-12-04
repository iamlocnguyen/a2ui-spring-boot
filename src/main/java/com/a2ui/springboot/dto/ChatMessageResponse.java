package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

@Schema(description = "Chat message representation")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatMessageResponse(
        UUID id,
        UUID sessionId,
        ChatMessageSender sender,
        String content,
        Instant createdAt,
        ChatMessageKind kind,
        UUID sourceMessageId,
        JsonNode uiPayload,
        Long surfaceRevision,
        Map<String, Object> surfaceState,
        UiPatchEnvelopeResponse patch
) {
    public ChatMessageResponse(
            UUID id,
            UUID sessionId,
            ChatMessageSender sender,
            String content,
            Instant createdAt
    ) {
        this(id, sessionId, sender, content, createdAt, ChatMessageKind.TEXT, null, null, null, null, null);
    }

    public ChatMessageResponse(
            UUID id,
            UUID sessionId,
            ChatMessageSender sender,
            String content,
            Instant createdAt,
            ChatMessageKind kind,
            UUID sourceMessageId,
            JsonNode uiPayload
    ) {
        this(id, sessionId, sender, content, createdAt, kind, sourceMessageId, uiPayload, null, null, null);
    }
}
