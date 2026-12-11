package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.MessageRole;
import java.time.Instant;
import java.util.UUID;

/**
 * REST response payload for a chat message.
 *
 * @param id message identifier
 * @param sessionId owning session identifier
 * @param role sender role ({@code USER} or {@code AI})
 * @param content text body of the message
 * @param createdAt creation timestamp
 * @param hasUi whether a {@code chat_ui} record is attached to this message
 */
public record MessageResponse(
        UUID id,
        UUID sessionId,
        MessageRole role,
        String content,
        Instant createdAt,
        boolean hasUi) {
}
