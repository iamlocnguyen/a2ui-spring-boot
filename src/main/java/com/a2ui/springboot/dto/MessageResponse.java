package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.MessageRole;
import java.time.Instant;
import java.util.UUID;

public record MessageResponse(UUID id, UUID sessionId, MessageRole role, String content, Instant createdAt) {
}
