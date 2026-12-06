package com.a2ui.springboot.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.TemplateActionResponse;
import com.a2ui.springboot.dto.UiTemplateSummaryResponse;
import com.a2ui.springboot.dto.UiTemplateViewResponse;
import com.a2ui.springboot.service.DatabaseMismatchException;
import com.a2ui.springboot.service.InvalidTemplateException;
import com.a2ui.springboot.service.NoUiSurfaceException;
import com.a2ui.springboot.service.SqlTimeoutException;
import com.a2ui.springboot.service.TemplateNameConflictException;
import com.a2ui.springboot.service.UiTemplateNotFoundException;
import com.a2ui.springboot.service.UiTemplateService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@WebMvcTest(controllers = UiTemplateController.class)
class UiTemplateControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UiTemplateService templateService;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void savesListsViewsActionsAndMapsAllErrorStatusCodes() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID tid = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-06T07:00:00Z");

        UiTemplateSummaryResponse summary = new UiTemplateSummaryResponse(tid, "dev", "Orders Form", true, now, now);
        when(templateService.saveFromSession(eq(sid), any(), eq("save-key-1")))
                .thenReturn(new UiTemplateService.SaveResult(summary, true));

        mockMvc.perform(post("/api/chat-sessions/{id}/templates", sid)
                        .header("Idempotency-Key", "save-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Orders Form\",\"pin\":true}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/a2ui/templates/" + tid + "/view"))
                .andExpect(jsonPath("$.id").value(tid.toString()))
                .andExpect(jsonPath("$.pinned").value(true));

        when(templateService.saveFromSession(eq(sid), any(), eq("save-key-1")))
                .thenReturn(new UiTemplateService.SaveResult(summary, false));
        mockMvc.perform(post("/api/chat-sessions/{id}/templates", sid)
                        .header("Idempotency-Key", "save-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Orders Form\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(tid.toString()));

        when(templateService.saveFromSession(eq(sid), any(), eq("no-ui")))
                .thenThrow(new NoUiSurfaceException("No UI surface"));
        mockMvc.perform(post("/api/chat-sessions/{id}/templates", sid)
                        .header("Idempotency-Key", "no-ui")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NO_UI_SURFACE"));

        when(templateService.saveFromSession(eq(sid), any(), eq("dup-name")))
                .thenThrow(new TemplateNameConflictException("Duplicate name"));
        mockMvc.perform(post("/api/chat-sessions/{id}/templates", sid)
                        .header("Idempotency-Key", "dup-name")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Orders Form\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TEMPLATE_NAME_CONFLICT"));

        when(templateService.saveFromSession(eq(sid), any(), eq("bad-name")))
                .thenThrow(new InvalidTemplateException("Invalid name"));
        mockMvc.perform(post("/api/chat-sessions/{id}/templates", sid)
                        .header("Idempotency-Key", "bad-name")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"bad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TEMPLATE_REQUEST"));

        UiTemplateViewResponse view = new UiTemplateViewResponse(
                tid,
                "dev",
                "Orders Form",
                true,
                mapper.valueToTree(Map.of("v", 1, "r", Map.of("t", "txt", "x", "Hello"))),
                Map.of(),
                List.of(),
                now
        );
        when(templateService.getView(tid, "dev")).thenReturn(view);
        mockMvc.perform(get("/api/a2ui/templates/{id}/view", tid).param("dbKey", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Orders Form"));

        when(templateService.getView(tid, "hr"))
                .thenThrow(new DatabaseMismatchException("dev", "hr"));
        mockMvc.perform(get("/api/a2ui/templates/{id}/view", tid).param("dbKey", "hr"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DATABASE_MISMATCH"));

        when(templateService.executeAction(eq(tid), any(), eq("dev")))
                .thenReturn(new TemplateActionResponse(tid, "Đã làm mới dữ liệu", view.uiPayload(), Map.of(), List.of()));
        mockMvc.perform(post("/api/a2ui/templates/{id}/actions", tid)
                        .param("dbKey", "dev")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buttonId\":\"sql_refresh\",\"values\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary").value("Đã làm mới dữ liệu"));

        when(templateService.executeAction(eq(tid), any(), eq("timeout")))
                .thenThrow(new SqlTimeoutException("Timed out"));
        mockMvc.perform(post("/api/a2ui/templates/{id}/actions", tid)
                        .param("dbKey", "timeout")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buttonId\":\"sql_refresh\",\"values\":{}}"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("SQL_TIMEOUT"));

        doNothing().when(templateService).delete(tid);
        mockMvc.perform(delete("/api/a2ui/templates/{id}", tid))
                .andExpect(status().isNoContent());

        doThrow(new UiTemplateNotFoundException(tid)).when(templateService).delete(tid);
        mockMvc.perform(delete("/api/a2ui/templates/{id}", tid))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TEMPLATE_NOT_FOUND"));
    }
}
