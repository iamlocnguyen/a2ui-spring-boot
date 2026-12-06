package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.ChatSessionStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@Schema(description = "Chat session representation")
public record ChatSessionResponse(
        UUID id,
        String title,
        ChatSessionStatus status,
        Instant createdAt,
        Instant updatedAt,
        Instant closedAt,
        String dbKey
) {
    public ChatSessionResponse(
            UUID id,
            String title,
            ChatSessionStatus status,
            Instant createdAt,
            Instant updatedAt,
            Instant closedAt
    ) {
        this(id, title, status, createdAt, updatedAt, closedAt, "dev");
    }
}
