package com.a2ui.springboot.dto;

/**
 * REST response payload for {@code POST /api/chat-sessions/{sessionId}/messages}.
 *
 * <p>For normal text exchanges, {@code ui} and {@code state} are {@code null}. For
 * {@code /edit-ui} exchanges, both {@code ui} and {@code state} are populated. For
 * {@code /edit-state} exchanges, {@code state} contains the updated state while {@code ui} is
 * {@code null}.
 *
 * @param userMessage saved user message
 * @param aiMessage saved AI message (prose only, without raw YAML blocks)
 * @param ui created/updated UI payload when the exchange produced a {@code chat_ui} (nullable)
 * @param state created/updated state payload when the exchange produced/updated {@code chat_state} (nullable)
 */
public record SendMessageResponse(
        MessageResponse userMessage,
        MessageResponse aiMessage,
        UiResponse ui,
        StateResponse state) {
}
