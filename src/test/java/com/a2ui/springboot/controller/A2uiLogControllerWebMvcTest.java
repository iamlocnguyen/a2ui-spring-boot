package com.a2ui.springboot.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.A2uiLogResponse;
import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.entity.A2uiLogStatus;
import com.a2ui.springboot.service.A2uiLogService;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = A2uiLogController.class)
class A2uiLogControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private A2uiLogService logService;

    @Test
    void listsLogsForSessionAndGlobalEndpointAndReturns404ForMissingSession() throws Exception {
        UUID sid = UUID.randomUUID();
        A2uiLogResponse entry = new A2uiLogResponse(
                UUID.randomUUID(),
                A2uiLogOperation.GENERATE_UI,
                A2uiLogStatus.FAILED,
                sid,
                null,
                null,
                null,
                "req-1",
                "LLM",
                "LLM_UNAVAILABLE",
                "LlmException",
                "LLM service unavailable",
                "gpt-4o-mini",
                25,
                null,
                0,
                140L,
                120L,
                Instant.parse("2026-12-03T08:45:00Z")
        );

        when(logService.listBySession(eq(sid), any()))
                .thenReturn(new PageImpl<>(List.of(entry), PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/api/chat-sessions/{sid}/a2ui-logs", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].operation").value("GENERATE_UI"))
                .andExpect(jsonPath("$.content[0].status").value("FAILED"))
                .andExpect(jsonPath("$.content[0].errorCode").value("LLM_UNAVAILABLE"));

        when(logService.listAll(any()))
                .thenReturn(new PageImpl<>(List.of(entry), PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/api/a2ui/logs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].llmModel").value("gpt-4o-mini"));

        UUID missing = UUID.randomUUID();
        when(logService.listBySession(eq(missing), any()))
                .thenThrow(new ChatSessionNotFoundException(missing));

        mockMvc.perform(get("/api/chat-sessions/{sid}/a2ui-logs", missing))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/chat-sessions/not-a-uuid/a2ui-logs"))
                .andExpect(status().isBadRequest());
    }
}
