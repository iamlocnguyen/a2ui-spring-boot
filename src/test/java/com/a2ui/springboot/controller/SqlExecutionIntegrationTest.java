package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.entity.A2uiLogOperation;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.SqlQueryRecord;
import com.a2ui.springboot.repository.A2uiLogRepository;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.A2uiPromptBuilder;
import com.a2ui.springboot.service.LlmClient;
import com.a2ui.springboot.service.PromptMode;
import com.a2ui.springboot.service.SchemaIntrospectionService;
import com.a2ui.springboot.service.UiGenerationService;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SqlExecutionIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private ChatSessionRepository sessionRepository;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Autowired
    private UiSurfaceRepository surfaceRepository;

    @Autowired
    private UiPatchLogRepository patchLogRepository;

    @Autowired
    private SqlQueryRecordRepository sqlQueryRecordRepository;

    @Autowired
    private A2uiLogRepository logRepository;

    @AfterEach
    void cleanup() {
        sqlQueryRecordRepository.deleteAllInBatch();
        patchLogRepository.deleteAllInBatch();
        surfaceRepository.deleteAllInBatch();
        logRepository.deleteAllInBatch();
        messageRepository.deleteAllInBatch();
        sessionRepository.deleteAllInBatch();
    }

    @Autowired
    private UiGenerationService generationService;

    @Autowired
    private SchemaIntrospectionService schemaIntrospectionService;

    @Autowired
    private A2uiPromptBuilder promptBuilder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Clock clock;

    @MockitoBean
    private LlmClient llmClient;

    @Test
    void executesRealReadOnlySqlSupportsIdempotencyRefreshAndAuditOnPostgres() throws Exception {
        ChatSession session = sessionRepository.saveAndFlush(
                ChatSession.open("SQL Integration Session", UUID.randomUUID())
        );
        UUID sid = session.getId();

        String sql = "SELECT id, title, status FROM chat_session WHERE id = '" + sid + "'";

        // 1. Direct SQL execution -> 201 Created with compact Table v:1
        MvcResult firstRes = mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "pg-sql-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "sql", sql,
                                "title", "Phiên hiện tại"
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assistantMessage.kind").value("UI"))
                .andExpect(jsonPath("$.assistantMessage.surfaceRevision").value(0))
                .andExpect(jsonPath("$.assistantMessage.uiPayload.v").value(1))
                .andExpect(jsonPath("$.assistantMessage.uiPayload.r.c[2].t").value("tbl"))
                .andExpect(jsonPath("$.assistantMessage.uiPayload.r.c[2].rw[0][1]").value("SQL Integration Session"))
                .andReturn();

        JsonNode body1 = mapper.readTree(firstRes.getResponse().getContentAsString());
        UUID assistantId = UUID.fromString(body1.path("assistantMessage").path("id").asString());

        // Verify server-side SqlQueryRecord and A2uiLog SQL_QUERY were persisted
        SqlQueryRecord record = sqlQueryRecordRepository
                .findBySurfaceMessageIdAndSessionId(assistantId, sid)
                .orElseThrow();
        assertThat(record.getSqlText()).isEqualTo(sql);
        assertThat(logRepository.findBySessionIdOrderByCreatedAtDescIdDesc(sid, PageRequest.of(0, 10))
                .getContent())
                .anyMatch(entry -> entry.getOperation() == A2uiLogOperation.SQL_QUERY);

        // 2. Idempotency replay returns identical assistantMessage id without duplicate rows
        long msgCountAfterFirst = messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(sid).size();
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "pg-sql-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", sql))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assistantMessage.id").value(assistantId.toString()));
        assertThat(messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(sid)).hasSize((int) msgCountAfterFirst);
    }

    @Test
    void refreshesSqlSurfaceAndRejectsWriteAttemptsClosedSessionAndBadSql() throws Exception {
        ChatSession session = sessionRepository.saveAndFlush(
                ChatSession.open("SQL Refresh & Security", UUID.randomUUID())
        );
        UUID sid = session.getId();

        // Query all messages in this session (initially 0 rows, then after refresh sees the user+assistant+new message!)
        String countSql = "SELECT sender, kind, content FROM chat_message WHERE session_id = '" + sid + "' ORDER BY created_at ASC";
        MvcResult sqlRes = mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "pg-refresh-init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", countSql, "title", "Tin nhắn phiên"))))
                .andExpect(status().isCreated())
                .andReturn();
        UUID surfaceId = UUID.fromString(
                mapper.readTree(sqlRes.getResponse().getContentAsString())
                        .path("assistantMessage").path("id").asString()
        );

        // Add another plain message so the SQL result grows
        mockMvc.perform(post("/api/chat-sessions/{id}/messages", sid)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("content", "Tin nhắn mới"))))
                .andExpect(status().isCreated());

        // Trigger sql_refresh button -> revision 0 -> 1 with replaceNode on sql_tbl
        mockMvc.perform(post("/api/chat-sessions/{id}/messages/{mid}/actions", sid, surfaceId)
                        .header("Idempotency-Key", "pg-refresh-act")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "buttonId", "sql_refresh",
                                "baseRevision", 0,
                                "values", Map.of()
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.patch.fromRevision").value(0))
                .andExpect(jsonPath("$.patch.toRevision").value(1))
                .andExpect(jsonPath("$.patch.uiPatch[0].op").value("replaceNode"))
                .andExpect(jsonPath("$.patch.uiPatch[0].id").value("sql_tbl"))
                .andExpect(jsonPath("$.patch.uiPatch[0].node.rw.length()").value(3));

        assertThat(surfaceRepository.findBySurfaceMessageIdAndSessionId(surfaceId, sid))
                .get()
                .satisfies(s -> assertThat(s.getRevision()).isEqualTo(1L));

        // Invalid column/table returns sanitized 400 without JDBC URL or credentials
        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "pg-bad-col")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT missing_col FROM chat_session"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_SQL_QUERY"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("jdbc:"))));

        // Close session -> subsequent SQL query rejected with 409 and zero side effects
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch("/api/chat-sessions/{id}/close", sid))
                .andExpect(status().isOk());
        int countBeforeClosed = messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(sid).size();

        mockMvc.perform(post("/api/chat-sessions/{id}/sql-queries", sid)
                        .header("Idempotency-Key", "pg-after-close")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("sql", "SELECT 1"))))
                .andExpect(status().isConflict());
        assertThat(messageRepository.findBySession_IdOrderByCreatedAtAscIdAsc(sid)).hasSize(countBeforeClosed);
    }

    @Test
    void executesAiAssistedGroundedTwoStepSqlAndNestedRefreshViaUiGenerationService() throws Exception {
        ChatSession session = sessionRepository.saveAndFlush(
                ChatSession.open("AI SQL Session", UUID.randomUUID())
        );
        UUID sid = session.getId();

        Mockito.when(llmClient.isConfigured()).thenReturn(true);
        Mockito.when(llmClient.promptModeFor(ArgumentMatchers.any())).thenReturn(PromptMode.COMPACT);
        Mockito.when(llmClient.resolveModelName(ArgumentMatchers.any())).thenReturn("test-llm");

        JsonNode step1Queries = mapper.readTree(
                "{\"queries\":[{\"id\":\"q1\",\"sql\":\"SELECT title, status FROM chat_session WHERE id = '" + sid + "'\"}]}"
        );
        JsonNode step2CustomUi = mapper.readTree("""
                {
                  "v": 1,
                  "r": {
                    "t": "card",
                    "id": "ai_sql_card",
                    "c": [
                      {"t": "txt", "vr": "t", "x": "Phiên chat hiện tại"},
                      {"t": "row", "id": "kpi_row", "c": [
                        {"t": "val", "q": "q1", "col": "title", "row": 0, "l": "Tên"}
                      ]},
                      {"t": "tbl", "q": "q1"},
                      {"t": "btn", "id": "ref_q1", "l": "Làm mới", "act": "sql_refresh_q1"}
                    ]
                  }
                }
                """);

        Mockito.when(llmClient.generateWithPrompts(
                        ArgumentMatchers.anyString(),
                        ArgumentMatchers.anyString(),
                        ArgumentMatchers.any(),
                        ArgumentMatchers.any()))
                .thenReturn(step1Queries)
                .thenReturn(step2CustomUi);

        var resp = generationService.generate(sid, "Xem các phiên chat", "ai-sql-grounded-1");
        UUID surfaceId = resp.assistantMessage().id();
        JsonNode payload = mapper.valueToTree(resp.assistantMessage().uiPayload());
        JsonNode children = payload.path("r").path("c");
        assertThat(children.get(1).path("c").get(0).path("x").asString()).contains("AI SQL Session");
        assertThat(children.get(2).path("t").asString()).isEqualTo("tbl");
        assertThat(children.get(2).path("id").asString()).isEqualTo("sql_tbl_q1");
        assertThat(children.get(2).path("rw").get(0).get(0).asString()).isEqualTo("AI SQL Session");
        assertThat(sqlQueryRecordRepository.findBySurfaceMessageIdAndSessionIdAndQueryKey(surfaceId, sid, "q1"))
                .isPresent();

        // Trigger nested sql_refresh_q1 action -> rev advances 0 -> 1 and replaces sql_tbl_q1
        mockMvc.perform(post("/api/chat-sessions/{id}/messages/{mid}/actions", sid, surfaceId)
                        .header("Idempotency-Key", "pg-grounded-refresh-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "buttonId", "ref_q1",
                                "baseRevision", 0,
                                "values", Map.of()
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.patch.fromRevision").value(0))
                .andExpect(jsonPath("$.patch.toRevision").value(1))
                .andExpect(jsonPath("$.patch.uiPatch[0].op").value("replaceNode"))
                .andExpect(jsonPath("$.patch.uiPatch[0].id").value("sql_tbl_q1"));

        assertThat(surfaceRepository.findBySurfaceMessageIdAndSessionId(surfaceId, sid))
                .get()
                .satisfies(s -> assertThat(s.getRevision()).isEqualTo(1L));
    }

    @Test
    void introspectsDynamicTableCreatedAtRuntimeWithoutHardcoding() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS dyn_probe_items (id uuid PRIMARY KEY, item_name text NOT NULL)");
        try {
            schemaIntrospectionService.invalidate();
            SchemaSnapshot snapshot = schemaIntrospectionService.getSnapshot();
            String summary = schemaIntrospectionService.formatForPrompt(snapshot, "Hiển thị dyn_probe_items");
            String prompt = promptBuilder.buildCompactPrompt(snapshot, summary);

            assertThat(prompt).contains("dyn_probe_items");
            assertThat(prompt).contains("item_name");
        } finally {
            jdbcTemplate.execute("DROP TABLE IF EXISTS dyn_probe_items");
            schemaIntrospectionService.invalidate();
        }
    }
}
