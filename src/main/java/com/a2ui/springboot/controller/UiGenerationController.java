package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.EditUiSurfaceRequest;
import com.a2ui.springboot.dto.GenerateUiRequest;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.StateUpdateRequest;
import com.a2ui.springboot.dto.SubmitUiActionRequest;
import com.a2ui.springboot.dto.UiErrorResponse;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse;
import com.a2ui.springboot.dto.UiSurfaceSnapshotResponse;
import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.service.A2uiLogService;
import com.a2ui.springboot.service.InvalidSqlQueryException;
import com.a2ui.springboot.service.InvalidUiActionException;
import com.a2ui.springboot.service.SqlTimeoutException;
import com.a2ui.springboot.service.InvalidUiPatchException;
import com.a2ui.springboot.service.LlmException;
import com.a2ui.springboot.service.LocalRateLimitException;
import com.a2ui.springboot.service.SurfaceRevisionConflictException;
import com.a2ui.springboot.service.UiActionAlreadySubmittedException;
import com.a2ui.springboot.service.UiActionService;
import com.a2ui.springboot.service.UiActionTargetGoneException;
import com.a2ui.springboot.service.UiGenerationInFlightException;
import com.a2ui.springboot.service.UiGenerationService;
import com.a2ui.springboot.service.UiMessageNotFoundException;
import com.a2ui.springboot.service.UiSurfaceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chat-sessions/{sessionId}")
@Tag(name = "A2UI", description = "Generate A2UI primitive surfaces via LLM, patch state/UI independently, and submit UI actions")
public class UiGenerationController extends ChatApiController {

    private final UiGenerationService generationService;
    private final UiActionService actionService;
    private final UiSurfaceService surfaceService;
    private final A2uiLogService logService;

    public UiGenerationController(
            UiGenerationService generationService,
            UiActionService actionService,
            UiSurfaceService surfaceService,
            A2uiLogService logService
    ) {
        this.generationService = generationService;
        this.actionService = actionService;
        this.surfaceService = surfaceService;
        this.logService = logService;
    }

    @PostMapping("/ui-generations")
    @Operation(summary = "Generate an A2UI primitive surface via LLM for an OPEN chat session")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "User prompt and Assistant UI message created"),
            @ApiResponse(responseCode = "400", description = "Invalid prompt, UUID, or Idempotency-Key"),
            @ApiResponse(responseCode = "404", description = "Chat session not found"),
            @ApiResponse(responseCode = "409", description = "Session CLOSED or generation already in progress"),
            @ApiResponse(responseCode = "429", description = "Rate limited"),
            @ApiResponse(responseCode = "502", description = "LLM invalid output or unavailable"),
            @ApiResponse(responseCode = "503", description = "LLM API key/model not configured"),
            @ApiResponse(responseCode = "504", description = "LLM request timed out")
    })
    public ResponseEntity<GenerateUiResponse> generateUi(
            @PathVariable UUID sessionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody GenerateUiRequest body
    ) {
        String requestedLlmId = body.llmId() != null && !body.llmId().isBlank() ? body.llmId().strip() : null;
        GenerateUiResponse response = logService.run(
                A2uiLogOperation.GENERATE_UI,
                sessionId,
                null,
                idempotencyKey,
                body.prompt().length(),
                scope -> requestedLlmId == null
                        ? generationService.generate(sessionId, body.prompt(), idempotencyKey, scope)
                        : generationService.generate(sessionId, body.prompt(), idempotencyKey, requestedLlmId, scope)
        );
        URI location = URI.create(
                "/api/chat-sessions/" + sessionId + "/messages/" + response.assistantMessage().id()
        );
        return ResponseEntity.created(location).body(response);
    }

    @PostMapping("/messages/{messageId}/actions")
    @Operation(summary = "Submit a button action from an A2UI surface")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Action recorded"),
            @ApiResponse(responseCode = "400", description = "Invalid buttonId, input values, or Idempotency-Key"),
            @ApiResponse(responseCode = "404", description = "Chat session or UI message not found"),
            @ApiResponse(responseCode = "409", description = "Session CLOSED or action already submitted")
    })
    public ResponseEntity<ChatMessageResponse> submitAction(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody SubmitUiActionRequest body
    ) {
        int inputChars = body.buttonId().length() + (body.values() != null ? body.values().toString().length() : 0);
        ChatMessageResponse created = logService.run(
                A2uiLogOperation.SUBMIT_ACTION,
                sessionId,
                messageId,
                idempotencyKey,
                inputChars,
                scope -> actionService.submitAction(sessionId, messageId, body, idempotencyKey, scope)
        );
        URI location = URI.create("/api/chat-sessions/" + sessionId + "/messages/" + created.id());
        return ResponseEntity.created(location).body(created);
    }

    @PostMapping("/messages/{messageId}/ui-edits")
    @Operation(summary = "Apply a targeted /edit UI patch on an existing A2UI surface")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Patch applied and revision incremented"),
            @ApiResponse(responseCode = "400", description = "Invalid prompt, targetId, or Idempotency-Key"),
            @ApiResponse(responseCode = "404", description = "Chat session or UI surface not found"),
            @ApiResponse(responseCode = "409", description = "Session CLOSED, edit in flight, or surface revision conflict"),
            @ApiResponse(responseCode = "422", description = "Semantic UI patch validation failed"),
            @ApiResponse(responseCode = "429", description = "Rate limited"),
            @ApiResponse(responseCode = "502", description = "LLM invalid patch or unavailable"),
            @ApiResponse(responseCode = "503", description = "LLM not configured"),
            @ApiResponse(responseCode = "504", description = "LLM request timed out")
    })
    public ResponseEntity<UiPatchEnvelopeResponse> editUiSurface(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody EditUiSurfaceRequest body
    ) {
        UiPatchEnvelopeResponse envelope = logService.run(
                A2uiLogOperation.EDIT_UI,
                sessionId,
                messageId,
                idempotencyKey,
                body.prompt().length(),
                scope -> surfaceService.editUi(sessionId, messageId, body, idempotencyKey, scope)
        );
        return ResponseEntity.ok(envelope);
    }

    @PostMapping("/messages/{messageId}/state-updates")
    @Operation(summary = "Update only the state layer of an existing A2UI surface without sending the UI tree")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "State patch applied and revision incremented"),
            @ApiResponse(responseCode = "400", description = "Invalid request or Idempotency-Key"),
            @ApiResponse(responseCode = "404", description = "Chat session or UI surface not found"),
            @ApiResponse(responseCode = "409", description = "Session CLOSED or surface revision conflict"),
            @ApiResponse(responseCode = "422", description = "Semantic state patch validation failed"),
            @ApiResponse(responseCode = "502", description = "LLM invalid state patch or unavailable"),
            @ApiResponse(responseCode = "503", description = "LLM not configured"),
            @ApiResponse(responseCode = "504", description = "LLM request timed out")
    })
    public ResponseEntity<UiPatchEnvelopeResponse> updateSurfaceState(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody StateUpdateRequest body
    ) {
        int inputChars = (body.prompt() != null ? body.prompt().length() : 0)
                + (body.statePatch() != null ? body.statePatch().toString().length() : 0);
        UiPatchEnvelopeResponse envelope = logService.run(
                A2uiLogOperation.UPDATE_STATE,
                sessionId,
                messageId,
                idempotencyKey,
                inputChars,
                scope -> surfaceService.updateState(sessionId, messageId, body, idempotencyKey, scope)
        );
        return ResponseEntity.ok(envelope);
    }

    @GetMapping("/messages/{messageId}/surface")
    @Operation(summary = "Fetch latest authoritative A2UI surface snapshot (compact v:1 document + state + revision)")
    public ResponseEntity<UiSurfaceSnapshotResponse> getSurfaceSnapshot(
            @PathVariable UUID sessionId,
            @PathVariable UUID messageId
    ) {
        return ResponseEntity.ok(surfaceService.getSnapshot(sessionId, messageId));
    }

    @ExceptionHandler(InvalidUiActionException.class)
    ResponseEntity<UiErrorResponse> handleInvalidUiAction(InvalidUiActionException ex) {
        return ResponseEntity.badRequest()
                .body(new UiErrorResponse("INVALID_UI_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(InvalidSqlQueryException.class)
    ResponseEntity<UiErrorResponse> handleInvalidSqlQuery(InvalidSqlQueryException ex) {
        return ResponseEntity.badRequest()
                .body(new UiErrorResponse("INVALID_SQL_QUERY", ex.getMessage()));
    }

    @ExceptionHandler(SqlTimeoutException.class)
    ResponseEntity<UiErrorResponse> handleSqlTimeout(SqlTimeoutException ex) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(new UiErrorResponse("SQL_TIMEOUT", ex.getMessage()));
    }

    @ExceptionHandler(InvalidUiPatchException.class)
    ResponseEntity<UiErrorResponse> handleInvalidUiPatch(InvalidUiPatchException ex) {
        return ResponseEntity.status(422)
                .body(new UiErrorResponse("INVALID_UI_PATCH", ex.getMessage()));
    }

    @ExceptionHandler(SurfaceRevisionConflictException.class)
    ResponseEntity<UiErrorResponse> handleRevisionConflict(SurfaceRevisionConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("SURFACE_REVISION_CONFLICT", ex.getMessage(), ex.getCurrentRevision()));
    }

    @ExceptionHandler(UiActionTargetGoneException.class)
    ResponseEntity<UiErrorResponse> handleActionTargetGone(UiActionTargetGoneException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("ACTION_TARGET_GONE", ex.getMessage()));
    }

    @ExceptionHandler(UiMessageNotFoundException.class)
    ResponseEntity<UiErrorResponse> handleUiMessageNotFound(UiMessageNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new UiErrorResponse("UI_MESSAGE_NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(UiGenerationInFlightException.class)
    ResponseEntity<UiErrorResponse> handleInFlight(UiGenerationInFlightException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("GENERATION_IN_PROGRESS", ex.getMessage()));
    }

    @ExceptionHandler(UiActionAlreadySubmittedException.class)
    ResponseEntity<UiErrorResponse> handleAlreadySubmitted(UiActionAlreadySubmittedException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("ALREADY_SUBMITTED", ex.getMessage()));
    }

    @ExceptionHandler(LocalRateLimitException.class)
    ResponseEntity<UiErrorResponse> handleLocalRateLimit(LocalRateLimitException ex) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()))
                .body(new UiErrorResponse("RATE_LIMITED", ex.getMessage()));
    }

    @ExceptionHandler(LlmException.class)
    ResponseEntity<UiErrorResponse> handleLlmException(LlmException ex) {
        return switch (ex.getErrorCode()) {
            case NOT_CONFIGURED -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new UiErrorResponse("LLM_NOT_CONFIGURED", "LLM service is not configured."));
            case RATE_LIMITED -> {
                ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS);
                if (ex.getRetryAfterSeconds() != null) {
                    builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()));
                }
                yield builder.body(new UiErrorResponse("RATE_LIMITED", "LLM rate limit exceeded."));
            }
            case TIMEOUT -> ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                    .body(new UiErrorResponse("LLM_TIMEOUT", "LLM request timed out."));
            case INVALID_OUTPUT -> ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(new UiErrorResponse("LLM_INVALID_OUTPUT", "LLM returned an invalid A2UI payload."));
            case UNAVAILABLE -> ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(new UiErrorResponse("LLM_UNAVAILABLE", "LLM service is temporarily unavailable."));
        };
    }
}
