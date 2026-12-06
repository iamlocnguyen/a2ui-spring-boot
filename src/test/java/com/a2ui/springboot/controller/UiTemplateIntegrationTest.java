package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.CreateChatSessionRequest;
import com.a2ui.springboot.dto.ExecuteSqlRequest;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.SaveUiTemplateRequest;
import com.a2ui.springboot.dto.TemplateActionRequest;
import com.a2ui.springboot.dto.TemplateActionResponse;
import com.a2ui.springboot.dto.UiErrorResponse;
import com.a2ui.springboot.dto.UiTemplateSummaryResponse;
import com.a2ui.springboot.dto.UiTemplateViewResponse;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.SqlWriteActionRecordRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.repository.UiTemplateRepository;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class UiTemplateIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private UiTemplateRepository templateRepository;

    @Autowired
    private SqlWriteActionRecordRepository sqlWriteActionRecordRepository;

    @Autowired
    private SqlQueryRecordRepository sqlQueryRecordRepository;

    @Autowired
    private UiPatchLogRepository patchLogRepository;

    @Autowired
    private UiSurfaceRepository surfaceRepository;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Autowired
    private ChatSessionRepository sessionRepository;

    @AfterEach
    void cleanup() {
        templateRepository.deleteAllInBatch();
        sqlWriteActionRecordRepository.deleteAllInBatch();
        sqlQueryRecordRepository.deleteAllInBatch();
        patchLogRepository.deleteAllInBatch();
        surfaceRepository.deleteAllInBatch();
        messageRepository.deleteAllInBatch();
        sessionRepository.deleteAllInBatch();
    }

    @Test
    void savesSqlSurfaceAllowsClosedSessionHydratesLiveViewRefreshesAndDeletes() {
        // 1. Open session
        ResponseEntity<ChatSessionResponse> sessionResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest("Template test session", "dev"),
                ChatSessionResponse.class
        );
        assertThat(sessionResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID sessionId = sessionResp.getBody().id();

        // 2. /save before any UI surface -> 409 NO_UI_SURFACE
        ResponseEntity<UiErrorResponse> noUiResp = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/templates",
                new SaveUiTemplateRequest("Empty", null, true),
                UiErrorResponse.class
        );
        assertThat(noUiResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(noUiResp.getBody().code()).isEqualTo("NO_UI_SURFACE");

        // 3. Generate a live SQL UI surface
        HttpHeaders sqlHeaders = new HttpHeaders();
        sqlHeaders.set("Idempotency-Key", "sql-" + UUID.randomUUID());
        ResponseEntity<GenerateUiResponse> sqlResp = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/sql-queries",
                new HttpEntity<>(new ExecuteSqlRequest("SELECT id, title, status FROM chat_session ORDER BY created_at DESC", "Danh sách phiên"), sqlHeaders),
                GenerateUiResponse.class
        );
        assertThat(sqlResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // 4. Close the session (verify /save still works on CLOSED sessions)
        ResponseEntity<ChatSessionResponse> closeResp = restTemplate.exchange(
                "/api/chat-sessions/" + sessionId + "/close",
                HttpMethod.PATCH,
                HttpEntity.EMPTY,
                ChatSessionResponse.class
        );
        assertThat(closeResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 5. Save template #1 (explicit name, pinned=true) with Idempotency-Key
        HttpHeaders saveHeaders = new HttpHeaders();
        saveHeaders.set("Idempotency-Key", "save-" + UUID.randomUUID());
        ResponseEntity<UiTemplateSummaryResponse> save1 = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/templates",
                new HttpEntity<>(new SaveUiTemplateRequest("Quản lý phiên", null, true), saveHeaders),
                UiTemplateSummaryResponse.class
        );
        assertThat(save1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(save1.getBody().pinned()).isTrue();
        UUID templateId = save1.getBody().id();

        // Replay with same Idempotency-Key -> 200 OK same ID
        ResponseEntity<UiTemplateSummaryResponse> replay = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/templates",
                new HttpEntity<>(new SaveUiTemplateRequest("Quản lý phiên", null, true), saveHeaders),
                UiTemplateSummaryResponse.class
        );
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(replay.getBody().id()).isEqualTo(templateId);

        // Duplicate explicit name (case-insensitive) -> 409 TEMPLATE_NAME_CONFLICT
        ResponseEntity<UiErrorResponse> dupResp = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/templates",
                new SaveUiTemplateRequest("QUẢN LÝ PHIÊN", null, false),
                UiErrorResponse.class
        );
        assertThat(dupResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(dupResp.getBody().code()).isEqualTo("TEMPLATE_NAME_CONFLICT");

        // 6. GET /pinned -> live hydrated view with zero errors
        ResponseEntity<UiTemplateViewResponse> pinnedView = restTemplate.getForEntity(
                "/api/a2ui/templates/pinned?dbKey=dev",
                UiTemplateViewResponse.class
        );
        assertThat(pinnedView.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pinnedView.getBody().id()).isEqualTo(templateId);
        assertThat(pinnedView.getBody().queryErrors()).isEmpty();
        assertThat(pinnedView.getBody().uiPayload().path("v").asInt()).isEqualTo(1);

        // 7. POST /actions (sql_refresh) -> live refreshed payload
        ResponseEntity<TemplateActionResponse> refreshResp = restTemplate.postForEntity(
                "/api/a2ui/templates/" + templateId + "/actions?dbKey=dev",
                new TemplateActionRequest("sql_refresh", Map.of()),
                TemplateActionResponse.class
        );
        assertThat(refreshResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refreshResp.getBody().summary()).contains("làm mới");
        assertThat(refreshResp.getBody().queryErrors()).isEmpty();

        // 8. Auto-named template #2 pins itself and unpins template #1 (partial unique index)
        ResponseEntity<UiTemplateSummaryResponse> save2 = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/templates",
                new SaveUiTemplateRequest(null, null, true),
                UiTemplateSummaryResponse.class
        );
        assertThat(save2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(save2.getBody().pinned()).isTrue();

        ResponseEntity<UiTemplateSummaryResponse[]> listResp = restTemplate.getForEntity(
                "/api/a2ui/templates?dbKey=dev",
                UiTemplateSummaryResponse[].class
        );
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listResp.getBody()).hasSize(2);
        long pinnedCount = java.util.Arrays.stream(listResp.getBody()).filter(UiTemplateSummaryResponse::pinned).count();
        assertThat(pinnedCount).isEqualTo(1);

        // 9. Delete pinned template #2 -> 204, subsequent GET /pinned -> 404 (no auto-repin)
        UUID template2Id = save2.getBody().id();
        ResponseEntity<Void> delResp = restTemplate.exchange(
                "/api/a2ui/templates/" + template2Id,
                HttpMethod.DELETE,
                HttpEntity.EMPTY,
                Void.class
        );
        assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        ResponseEntity<UiErrorResponse> afterDelPinned = restTemplate.getForEntity(
                "/api/a2ui/templates/pinned?dbKey=dev",
                UiErrorResponse.class
        );
        assertThat(afterDelPinned.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(afterDelPinned.getBody().code()).isEqualTo("TEMPLATE_NOT_FOUND");
    }
}
