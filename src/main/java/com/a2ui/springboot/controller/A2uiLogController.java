package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.A2uiLogResponse;
import com.a2ui.springboot.service.A2uiLogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "A2UI Logs", description = "Inspect A2UI generation and action execution logs")
public class A2uiLogController extends ChatApiController {

    private final A2uiLogService logService;

    public A2uiLogController(A2uiLogService logService) {
        this.logService = logService;
    }

    @GetMapping("/api/chat-sessions/{sessionId}/a2ui-logs")
    @Operation(summary = "List A2UI execution logs for a chat session (newest first)")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Page of A2UI logs"),
            @ApiResponse(responseCode = "400", description = "Invalid UUID"),
            @ApiResponse(responseCode = "404", description = "Chat session not found")
    })
    public Page<A2uiLogResponse> listBySession(
            @PathVariable UUID sessionId,
            @ParameterObject @PageableDefault(size = 20) Pageable pageable
    ) {
        return logService.listBySession(sessionId, pageable);
    }

    @GetMapping("/api/a2ui/logs")
    @Operation(summary = "List all A2UI execution logs across sessions (newest first)")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Page of A2UI logs")
    })
    public Page<A2uiLogResponse> listAll(
            @ParameterObject @PageableDefault(size = 20) Pageable pageable
    ) {
        return logService.listAll(pageable);
    }
}
