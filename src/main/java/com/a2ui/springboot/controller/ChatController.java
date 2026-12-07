package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.CreateSessionRequest;
import com.a2ui.springboot.dto.MessageResponse;
import com.a2ui.springboot.dto.SendMessageRequest;
import com.a2ui.springboot.dto.SendMessageResponse;
import com.a2ui.springboot.dto.SessionResponse;
import com.a2ui.springboot.service.ChatService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chat-sessions")
@RequiredArgsConstructor
public class ChatController {

    private final ChatService chatService;

    @PostMapping
    public ResponseEntity<SessionResponse> createSession(
            @Valid @RequestBody(required = false) CreateSessionRequest request) {
        SessionResponse response = chatService.createSession(request == null ? null : request.title());
        return ResponseEntity.status(201).body(response);
    }

    @GetMapping
    public ResponseEntity<List<SessionResponse>> listSessions() {
        List<SessionResponse> responses = chatService.listSessions();
        return ResponseEntity.ok(responses);
    }

    @DeleteMapping("/{sessionId}")
    public ResponseEntity<Void> deleteSession(@PathVariable UUID sessionId) {
        chatService.deleteSession(sessionId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{sessionId}/messages")
    public ResponseEntity<List<MessageResponse>> listMessages(@PathVariable UUID sessionId) {
        List<MessageResponse> responses = chatService.listMessages(sessionId);
        return ResponseEntity.ok(responses);
    }

    @PostMapping("/{sessionId}/messages")
    public ResponseEntity<SendMessageResponse> sendMessage(
            @PathVariable UUID sessionId,
            @Valid @RequestBody SendMessageRequest request) {
        SendMessageResponse response = chatService.sendMessage(sessionId, request.content());
        return ResponseEntity.status(201).body(response);
    }
}
