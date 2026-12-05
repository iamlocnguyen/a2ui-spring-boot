package com.a2ui.springboot.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.service.A2uiLogScope;
import com.a2ui.springboot.service.A2uiLogService;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import com.a2ui.springboot.service.InvalidSqlQueryException;
import com.a2ui.springboot.service.SqlQueryService;
import com.a2ui.springboot.service.SqlTimeoutException;
import com.a2ui.springboot.service.UiGenerationInFlightException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@WebMvcTest(controllers = SqlQueryController.class)
class SqlQueryControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SqlQueryService sqlQueryService;

    @MockitoBean
    private A2uiLogService logService;

    private final ObjectMapper mapper = new ObjectMapper();

    @SuppressWarnings("unchecked")
    @BeforeEach
    void wireLogService() {
        when(logService.run(any(), any(), any(), any(), any(Integer.class), any()))
                .thenAnswer(inv -> {
                    Function<A2uiLogScope, Object> fn = inv.getArgument(5);
                    return fn.apply(new A2uiLogScope());
                });
    }

    @Test
    void executesSqlAndMapsValidationTimeoutConflictAndClosedErrorsSafely() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID uid = UUID.randomUUID();
        UUID aid = UUID.randomUUID();

        GenerateUiResponse okResponse = new GenerateUiResponse(
                new ChatMessageResponse(uid, sid, ChatMessageSender.USER, "SELECT 1", Instant.now()),
                new ChatMessageResponse(
                        aid,
                        sid,
                        ChatMessageSender.ASSISTANT,
                        "Kết quả truy vấn SQL",
                        Instant.now(),
                        ChatMessageKind.UI,
                        uid,
                        mapper.valueToTree(Map.of("v", 1, "r", Map.of("t", "tbl", "cols", List.of(List.of("x", "n")), "rw", List.of(List.of(1))))),
                        0L,
                        Map.of(),
                        null
                )
        );
        when(sqlQueryService.executeSql(eq(sid), eq("SELECT 1"), eq(null), eq("sql-key-1"), any()))
                .thenReturn(okResponse);

        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "sql-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/chat-sessions/" + sid + "/messages/" + aid))
                .andExpect(jsonPath("$.assistantMessage.uiPayload.r.t").value("tbl"));

        // S1/S2: Blank SQL rejected by Bean Validation (400)
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "sql-key-blank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "   "))))
                .andExpect(status().isBadRequest());

        // S3: Guard rejects DML (400 INVALID_SQL_QUERY, no stack trace)
        when(sqlQueryService.executeSql(eq(sid), eq("DELETE FROM chat_session"), any(), eq("sql-key-bad"), any()))
                .thenThrow(new InvalidSqlQueryException("Only read-only SELECT or WITH queries are allowed"));
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "sql-key-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "DELETE FROM chat_session"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SQL_QUERY"))
                .andExpect(content().string(not(containsString("Exception"))));

        // S7: Timeout -> 504 SQL_TIMEOUT
        when(sqlQueryService.executeSql(eq(sid), eq("SELECT slow"), any(), eq("sql-key-to"), any()))
                .thenThrow(new SqlTimeoutException("SQL query timed out"));
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "sql-key-to")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT slow"))))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("SQL_TIMEOUT"));

        // S5: In-flight -> 409 GENERATION_IN_PROGRESS
        when(sqlQueryService.executeSql(eq(sid), eq("SELECT busy"), any(), eq("sql-key-busy"), any()))
                .thenThrow(new UiGenerationInFlightException("Busy"));
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "sql-key-busy")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT busy"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("GENERATION_IN_PROGRESS"));

        // S4: Closed session -> 409, Missing session -> 404
        when(sqlQueryService.executeSql(eq(sid), eq("SELECT closed"), any(), eq("sql-key-closed"), any()))
                .thenThrow(new ChatSessionAlreadyClosedException(sid));
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "sql-key-closed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT closed"))))
                .andExpect(status().isConflict());

        UUID missingId = UUID.randomUUID();
        when(sqlQueryService.executeSql(eq(missingId), eq("SELECT 1"), any(), eq("sql-key-404"), any()))
                .thenThrow(new ChatSessionNotFoundException(missingId));
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", missingId)
                        .header("Idempotency-Key", "sql-key-404")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andExpect(status().isNotFound());
    }
}
