package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.SaveUiTemplateRequest;
import com.a2ui.springboot.dto.TemplateActionRequest;
import com.a2ui.springboot.dto.TemplateActionResponse;
import com.a2ui.springboot.dto.UiErrorResponse;
import com.a2ui.springboot.dto.UiTemplateSummaryResponse;
import com.a2ui.springboot.dto.UiTemplateViewResponse;
import com.a2ui.springboot.service.InvalidSqlQueryException;
import com.a2ui.springboot.service.InvalidTemplateException;
import com.a2ui.springboot.service.InvalidUiActionException;
import com.a2ui.springboot.service.NoUiSurfaceException;
import com.a2ui.springboot.service.SqlTimeoutException;
import com.a2ui.springboot.service.TemplateNameConflictException;
import com.a2ui.springboot.service.UiMessageNotFoundException;
import com.a2ui.springboot.service.UiTemplateNotFoundException;
import com.a2ui.springboot.service.UiTemplateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "A2UI Templates", description = "Save reusable A2UI templates via /save and render live Pinned Form Views")
public class UiTemplateController extends ChatApiController {

    private final UiTemplateService templateService;

    public UiTemplateController(UiTemplateService templateService) {
        this.templateService = templateService;
    }

    @PostMapping("/api/chat-sessions/{sessionId}/templates")
    @Operation(summary = "Save a UI surface from a chat session as a reusable template (/save)")
    public ResponseEntity<UiTemplateSummaryResponse> saveFromSession(
            @PathVariable UUID sessionId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) SaveUiTemplateRequest body
    ) {
        UiTemplateService.SaveResult result = templateService.saveFromSession(sessionId, body, idempotencyKey);
        if (!result.created()) {
            return ResponseEntity.ok(result.template());
        }
        URI location = URI.create("/api/a2ui/templates/" + result.template().id() + "/view");
        return ResponseEntity.created(location).body(result.template());
    }

    @GetMapping("/api/a2ui/templates")
    @Operation(summary = "List saved A2UI templates for a database")
    public List<UiTemplateSummaryResponse> list(
            @RequestParam(value = "dbKey", required = false) String dbKey
    ) {
        return templateService.list(dbKey);
    }

    @GetMapping("/api/a2ui/templates/pinned")
    @Operation(summary = "Load the pinned default A2UI template with fresh live SQL data")
    public UiTemplateViewResponse getPinned(
            @RequestParam(value = "dbKey", required = false) String dbKey
    ) {
        return templateService.getPinnedView(dbKey);
    }

    @GetMapping("/api/a2ui/templates/{templateId}/view")
    @Operation(summary = "Load a saved A2UI template for Form View with fresh live SQL data")
    public UiTemplateViewResponse getView(
            @PathVariable UUID templateId,
            @RequestParam(value = "dbKey", required = false) String dbKey
    ) {
        return templateService.getView(templateId, dbKey);
    }

    @PostMapping("/api/a2ui/templates/{templateId}/actions")
    @Operation(summary = "Execute a button action (refresh, SQL write, or form submit) on a saved template")
    public TemplateActionResponse executeAction(
            @PathVariable UUID templateId,
            @RequestParam(value = "dbKey", required = false) String dbKey,
            @Valid @RequestBody TemplateActionRequest body
    ) {
        return templateService.executeAction(templateId, body, dbKey);
    }

    @PostMapping("/api/a2ui/templates/{templateId}/pin")
    @Operation(summary = "Pin a saved template as the default Form View for its database")
    public UiTemplateSummaryResponse pin(@PathVariable UUID templateId) {
        return templateService.pin(templateId);
    }

    @DeleteMapping("/api/a2ui/templates/{templateId}/pin")
    @Operation(summary = "Unpin a saved template")
    public ResponseEntity<Void> unpin(@PathVariable UUID templateId) {
        templateService.unpin(templateId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/api/a2ui/templates/{templateId}")
    @Operation(summary = "Delete a saved template and its SQL definitions")
    public ResponseEntity<Void> delete(@PathVariable UUID templateId) {
        templateService.delete(templateId);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler({UiTemplateNotFoundException.class, UiMessageNotFoundException.class})
    ResponseEntity<UiErrorResponse> handleNotFound(RuntimeException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new UiErrorResponse("TEMPLATE_NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(NoUiSurfaceException.class)
    ResponseEntity<UiErrorResponse> handleNoUiSurface(NoUiSurfaceException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("NO_UI_SURFACE", ex.getMessage()));
    }

    @ExceptionHandler(TemplateNameConflictException.class)
    ResponseEntity<UiErrorResponse> handleNameConflict(TemplateNameConflictException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new UiErrorResponse("TEMPLATE_NAME_CONFLICT", ex.getMessage()));
    }

    @ExceptionHandler({InvalidTemplateException.class, InvalidUiActionException.class, InvalidSqlQueryException.class})
    ResponseEntity<UiErrorResponse> handleBadRequest(RuntimeException ex) {
        return ResponseEntity.badRequest()
                .body(new UiErrorResponse("INVALID_TEMPLATE_REQUEST", ex.getMessage()));
    }

    @ExceptionHandler(SqlTimeoutException.class)
    ResponseEntity<UiErrorResponse> handleSqlTimeout(SqlTimeoutException ex) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(new UiErrorResponse("SQL_TIMEOUT", ex.getMessage()));
    }
}
