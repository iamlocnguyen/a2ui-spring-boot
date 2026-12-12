package com.a2ui.springboot.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

/**
 * Request body for {@code POST /api/chat-sessions/{sessionId}/messages} and its streaming sibling
 * {@code /messages/stream}.
 *
 * <p>For normal text or slash-command turns, {@code content} must be non-blank and {@code action}
 * is {@code null}. For interactive UI button turns, {@code action} is provided and {@code content}
 * may be omitted (the server synthesizes a readable label for chat history).
 *
 * @param content user message text (required when {@code action} is {@code null})
 * @param action optional UI button action metadata and latest client state snapshot
 */
public record SendMessageRequest(
        @Size(max = 2000, message = "Nội dung tin nhắn tối đa 2000 ký tự")
        String content,
        @Valid UiActionRequest action) {
}
