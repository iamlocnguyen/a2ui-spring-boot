package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.ExecuteSqlRequest;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.UiErrorResponse;
import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.service.A2uiLogService;
import com.a2ui.springboot.service.InvalidSqlQueryException;
import com.a2ui.springboot.service.InvalidUiActionException;
import com.a2ui.springboot.service.SqlQueryService;
import com.a2ui.springboot.service.SqlTimeoutException;
import com.a2ui.springboot.service.UiGenerationInFlightException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chat-sessions/{sessionId}")
@Tag(name = "A2UI SQL", description = "Execute read-only SQL queries and render dynamic A2UI Table surfaces")
public class SqlQueryController extends ChatApiController {

    private final SqlQueryService sqlQueryService;
    private final A2uiLogService logService;

    public SqlQueryController(SqlQueryService sqlQueryService, A2uiLogService logService) {
        this.sqlQueryService = sqlQueryService;
        this.logService = logService;
    }

    @PostMapping("/sql-queries")
    @Operation(summary = "Execute a read-only SELECT/WITH SQL query and render an A2UI Table surface")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "User SQL message and Assistant Table UI created"),
            @ApiResponse(responseCode = "400", description = "Disallowed/invalid SQL query, UUID, or Idempotency-Key"),
            @ApiResponse(responseCode = "404", description = "Chat session not found"),
            @ApiResponse(responseCode = "409", description = "Session CLOSED or execution already in progress"),
            @ApiResponse(responseCode = "504", description = "SQL execution exceeded timeout limit")
    })
    public ResponseEntity<GenerateUiResponse> executeSql(
            @PathVariable UUID sessionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ExecuteSqlRequest body
    ) {
        GenerateUiResponse response = logService.run(
                A2uiLogOperation.SQL_QUERY,
                sessionId,
                null,
                idempotencyKey,
                body.sql().length(),
                scope -> sqlQueryService.executeSql(sessionId, body.sql(), body.title(), idempotencyKey, scope)
        );
        URI location = URI.create(
                "/api/chat-sessions/" + sessionId + "/messages/" + response.assistantMessage().id()
        );
        return ResponseEntity.created(location).body(response);
    }

    @ExceptionHandler(InvalidSqlQueryException.class)
    ResponseEntity<UiErrorResponse> handleInvalidSqlQuery(InvalidSqlQueryException ex) {
        return ResponseEntity.badRequest()
                .body(new UiErrorResponse("INVALID_SQL_QUERY", ex.getMessage()));
    }

    @ExceptionHandler(InvalidUiActionException.class)
    ResponseEntity<UiErrorResponse> handleInvalidUiAction(InvalidUiActionException ex) {
        return ResponseEntity.badRequest()
                .body(new UiErrorResponse("INVALID_UI_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(UiGenerationInFlightException.class)
    ResponseEntity<UiErrorResponse> handleInFlight(UiGenerationInFlightException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("GENERATION_IN_PROGRESS", ex.getMessage()));
    }

    @ExceptionHandler(SqlTimeoutException.class)
    ResponseEntity<UiErrorResponse> handleSqlTimeout(SqlTimeoutException ex) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(new UiErrorResponse("SQL_TIMEOUT", ex.getMessage()));
    }
}
