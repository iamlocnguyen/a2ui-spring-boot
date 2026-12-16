package com.a2ui.springboot.dto;

/**
 * REST response payload for {@code POST /api/chat-sessions/{sessionId}/messages} and the SSE
 * {@code done} event.
 *
 * <p>For normal text exchanges, all UI and state fields are {@code null}. For full UI creation or
 * replacement, {@code ui} and {@code state} are populated. For incremental patch turns,
 * {@code uiPatch} and/or {@code statePatch} carry only the sanitized deltas for the client to
 * merge into its active UI/state.
 *
 * @param userMessage saved user message
 * @param aiMessage saved AI message (prose only, without raw YAML blocks)
 * @param ui full created/replaced UI payload when a turn produced a full {@code chat_ui} (nullable)
 * @param state full state payload when a turn produced/replaced full {@code chat_state} (nullable)
 * @param uiPatch incremental UI patch operations when a turn patched the existing UI (nullable)
 * @param statePatch incremental state merge patch when a turn patched {@code chat_state} (nullable)
 */
public record SendMessageResponse(
        MessageResponse userMessage,
        MessageResponse aiMessage,
        UiResponse ui,
        StateResponse state,
        UiPatchPayload uiPatch,
        StatePatchPayload statePatch) {
}
