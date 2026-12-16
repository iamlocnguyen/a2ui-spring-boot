package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.ReplaceStateRequest;
import com.a2ui.springboot.dto.ReplaceUiRequest;
import com.a2ui.springboot.dto.SavedUiResponse;
import com.a2ui.springboot.dto.StateResponse;
import com.a2ui.springboot.dto.UiResponse;
import com.a2ui.springboot.service.ChatStateService;
import com.a2ui.springboot.service.ChatUiService;
import com.a2ui.springboot.service.SavedUiService;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller exposing separate endpoints for {@code chat_ui} (UI layout structure) and
 * {@code chat_state} (dynamic user/application state) attached 1-to-1 to AI chat messages.
 */
@RestController
@RequestMapping("/api/chat-sessions/{sessionId}/messages/{messageId}")
@RequiredArgsConstructor
public class ChatUiController {

    private final ChatUiService chatUiService;
    private final ChatStateService chatStateService;
    private final SavedUiService savedUiService;

    /**
     * Fetches the UI structure attached to a message.
     *
     * @param sessionId owning session identifier
     * @param messageId target message identifier
     * @return {@code 200 OK} with {@link UiResponse}
     */
    @GetMapping("/ui")
    public ResponseEntity<UiResponse> getUi(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId) {
        return ResponseEntity.ok(chatUiService.getUi(sessionId, messageId));
    }

    /**
     * Creates (and initializes an empty {@code chat_state}) or replaces the full UI structure.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request replacement UI payload
     * @return {@code 200 OK} with {@link UiResponse}
     */
    @PutMapping("/ui")
    public ResponseEntity<UiResponse> replaceUi(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId,
            @Valid @RequestBody ReplaceUiRequest request) {
        return ResponseEntity.ok(chatUiService.replaceUi(sessionId, messageId, request));
    }

    /**
     * Fetches the dynamic state paired with a message's UI.
     *
     * @param sessionId owning session identifier
     * @param messageId target message identifier
     * @return {@code 200 OK} with {@link StateResponse}
     */
    @GetMapping("/state")
    public ResponseEntity<StateResponse> getState(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId) {
        return ResponseEntity.ok(chatStateService.getState(sessionId, messageId));
    }

    /**
     * Replaces the entire dynamic state object without modifying {@code chat_ui}.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier
     * @param request full state JSON object
     * @return {@code 200 OK} with {@link StateResponse}
     */
    @PutMapping("/state")
    public ResponseEntity<StateResponse> replaceState(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId,
            @Valid @RequestBody ReplaceStateRequest request) {
        return ResponseEntity.ok(chatStateService.replaceState(sessionId, messageId, request));
    }

    /**
     * Saves the message's variable-bound UI layout as a reusable prompt template without storing
     * database row snapshots.
     *
     * @param sessionId owning session identifier
     * @param messageId target AI message identifier owning the UI
     * @return {@code 200 OK} with {@link SavedUiResponse}
     */
    @PostMapping("/save-ui")
    public ResponseEntity<SavedUiResponse> saveUiTemplate(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId) {
        return ResponseEntity.ok(savedUiService.saveFromMessage(sessionId, messageId));
    }
}
