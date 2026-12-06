package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.CreateChatSessionRequest;
import com.a2ui.springboot.service.ChatSessionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.net.URI;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chat-sessions")
@Tag(name = "Chat Sessions", description = "Open, inspect, list, and close chat sessions")
public class ChatSessionController extends ChatApiController {

    private final ChatSessionService service;

    public ChatSessionController(ChatSessionService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(
            summary = "Open a new chat session",
            description = "Creates a new OPEN chat session in PostgreSQL. Supports optional Idempotency-Key header."
    )
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Chat session created"),
            @ApiResponse(responseCode = "200", description = "Existing chat session returned for duplicate Idempotency-Key"),
            @ApiResponse(responseCode = "400", description = "Invalid title, header, or malformed JSON")
    })
    public ResponseEntity<ChatSessionResponse> create(
            @Parameter(description = "Optional UUID to make session creation idempotent across retries")
            @RequestHeader(value = "Idempotency-Key", required = false) UUID idempotencyKey,
            @Valid @RequestBody(required = false) CreateChatSessionRequest body
    ) {
        String rawTitle = (body == null) ? null : body.title();
        String rawDbKey = (body == null) ? null : body.dbKey();
        ChatSessionService.OpenResult result = (rawDbKey == null || rawDbKey.isBlank())
                ? service.open(rawTitle, idempotencyKey)
                : service.open(rawTitle, idempotencyKey, rawDbKey);
        if (!result.created()) {
            return ResponseEntity.ok(result.session());
        }
        URI location = URI.create("/api/chat-sessions/" + result.session().id());
        return ResponseEntity.created(location).body(result.session());
    }

    @GetMapping
    @Operation(summary = "List chat sessions ordered newest first")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Paged list of chat sessions"),
            @ApiResponse(responseCode = "400", description = "Invalid pagination parameters")
    })
    public Page<ChatSessionResponse> list(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int size
    ) {
        return service.list(page, size);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a chat session by ID")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Chat session found"),
            @ApiResponse(responseCode = "400", description = "Invalid UUID"),
            @ApiResponse(responseCode = "404", description = "Chat session not found")
    })
    public ChatSessionResponse get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PatchMapping("/{id}/close")
    @Operation(summary = "Close an open chat session")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Chat session closed"),
            @ApiResponse(responseCode = "400", description = "Invalid UUID"),
            @ApiResponse(responseCode = "404", description = "Chat session not found"),
            @ApiResponse(responseCode = "409", description = "Chat session already closed or concurrently modified")
    })
    public ChatSessionResponse close(@PathVariable UUID id) {
        return service.close(id);
    }
}
