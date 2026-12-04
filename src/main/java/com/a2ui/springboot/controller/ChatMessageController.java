package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.SendChatMessageRequest;
import com.a2ui.springboot.service.ChatMessageService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chat-sessions/{sessionId}/messages")
@Tag(name = "Chat Messages", description = "Send and list messages inside a chat session")
public class ChatMessageController extends ChatApiController {

    private final ChatMessageService service;

    public ChatMessageController(ChatMessageService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(summary = "Send a message in an OPEN chat session")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Message created"),
            @ApiResponse(responseCode = "400", description = "Invalid content, UUID, or malformed JSON"),
            @ApiResponse(responseCode = "404", description = "Chat session not found"),
            @ApiResponse(responseCode = "409", description = "Chat session is CLOSED")
    })
    public ResponseEntity<ChatMessageResponse> send(
            @PathVariable UUID sessionId,
            @Valid @RequestBody SendChatMessageRequest body
    ) {
        ChatMessageResponse created = service.send(sessionId, body.content());
        URI location = URI.create("/api/chat-sessions/" + sessionId + "/messages/" + created.id());
        return ResponseEntity.created(location).body(created);
    }

    @GetMapping
    @Operation(summary = "List messages in a chat session ordered chronologically")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "List of chat messages"),
            @ApiResponse(responseCode = "400", description = "Invalid UUID"),
            @ApiResponse(responseCode = "404", description = "Chat session not found")
    })
    public List<ChatMessageResponse> list(@PathVariable UUID sessionId) {
        return service.list(sessionId);
    }
}
