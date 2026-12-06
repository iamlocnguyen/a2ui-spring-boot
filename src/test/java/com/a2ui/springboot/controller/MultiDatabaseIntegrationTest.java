package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.CreateChatSessionRequest;
import com.a2ui.springboot.dto.DatabaseInfoResponse;
import com.a2ui.springboot.dto.ExecuteSqlRequest;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.dto.SubmitUiActionRequest;
import com.a2ui.springboot.dto.UiErrorResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.SqlQueryRecord;
import com.a2ui.springboot.entity.SqlWriteActionRecord;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.SqlWriteActionRecordRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.SchemaIntrospectionService;
import com.a2ui.springboot.service.UserDatabaseRegistry;
import java.time.Instant;
import java.util.List;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class MultiDatabaseIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private UserDatabaseRegistry registry;

    @Autowired
    private SchemaIntrospectionService schemaIntrospectionService;

    @Autowired
    private SqlQueryRecordRepository sqlQueryRecordRepository;

    @Autowired
    private SqlWriteActionRecordRepository sqlWriteActionRecordRepository;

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
        sqlWriteActionRecordRepository.deleteAllInBatch();
        sqlQueryRecordRepository.deleteAllInBatch();
        patchLogRepository.deleteAllInBatch();
        surfaceRepository.deleteAllInBatch();
        messageRepository.deleteAllInBatch();
        sessionRepository.deleteAllInBatch();
    }

    @Test
    void listsDatabasesAndRejectsUnknownDbKey() {
        ResponseEntity<DatabaseInfoResponse[]> listResp = restTemplate.getForEntity(
                "/api/a2ui/databases",
                DatabaseInfoResponse[].class
        );
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listResp.getBody()).isNotNull();
        assertThat(listResp.getBody()).extracting(DatabaseInfoResponse::key)
                .contains("dev", "retail", "hr", "clinic");

        ResponseEntity<UiErrorResponse> badResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest("Bad DB", "unknown_db"),
                UiErrorResponse.class
        );
        assertThat(badResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badResp.getBody()).isNotNull();
        assertThat(badResp.getBody().code()).isEqualTo("INVALID_DATABASE_KEY");
    }

    @Test
    void isolatesUserDatabasesForIntrospectionAndSqlExecution() {
        boolean allUsersReady = registry.listDatabases().stream()
                .filter(d -> !d.key().equals("dev"))
                .allMatch(DatabaseInfoResponse::available);
        if (!allUsersReady) {
            return;
        }

        SchemaSnapshot retailSchema = schemaIntrospectionService.getSnapshot("retail");
        SchemaSnapshot hrSchema = schemaIntrospectionService.getSnapshot("hr");
        SchemaSnapshot clinicSchema = schemaIntrospectionService.getSnapshot("clinic");

        assertThat(retailSchema.tables()).extracting(SchemaSnapshot.TableInfo::name)
                .containsExactly("retail_orders");
        assertThat(hrSchema.tables()).extracting(SchemaSnapshot.TableInfo::name)
                .containsExactly("employee_records");
        assertThat(clinicSchema.tables()).extracting(SchemaSnapshot.TableInfo::name)
                .containsExactly("clinic_visits");

        ResponseEntity<ChatSessionResponse> sessionResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest("Retail Session", "retail"),
                ChatSessionResponse.class
        );
        assertThat(sessionResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(sessionResp.getBody()).isNotNull();
        assertThat(sessionResp.getBody().dbKey()).isEqualTo("retail");
        UUID sessionId = sessionResp.getBody().id();

        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<GenerateUiResponse> sqlOk = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/sql-queries",
                new HttpEntity<>(new ExecuteSqlRequest("SELECT order_code, total_amount FROM retail_orders ORDER BY id LIMIT 5", "Top Retail"), headers),
                GenerateUiResponse.class
        );
        assertThat(sqlOk.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // S3: Cross-DB isolation - retail session cannot query HR table
        HttpHeaders crossHeaders = new HttpHeaders();
        crossHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<UiErrorResponse> crossErr = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/sql-queries",
                new HttpEntity<>(new ExecuteSqlRequest("SELECT * FROM employee_records", "Cross DB"), crossHeaders),
                UiErrorResponse.class
        );
        assertThat(crossErr.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(crossErr.getBody()).isNotNull();
        assertThat(crossErr.getBody().code()).isEqualTo("INVALID_SQL_QUERY");
    }

    @Test
    void executesParameterizedWriteAndAutoRefreshesBoundTable() {
        boolean allUsersReady = registry.listDatabases().stream()
                .filter(d -> !d.key().equals("dev"))
                .allMatch(DatabaseInfoResponse::available);
        if (!allUsersReady) {
            return;
        }

        ResponseEntity<ChatSessionResponse> sessionResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest("HR Write Session", "hr"),
                ChatSessionResponse.class
        );
        assertThat(sessionResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID sessionId = sessionResp.getBody().id();
        ChatSession session = sessionRepository.findById(sessionId).orElseThrow();

        Instant now = Instant.now();
        ChatMessage userMsg = messageRepository.saveAndFlush(
                ChatMessage.createUserMessage(session, "manage hr", now, UUID.randomUUID().toString())
        );

        String docJson = """
                {"version":"0.1","root":{"type":"Card","id":"root","children":[
                  {"type":"TextInput","id":"emp_code","label":"Code","stateKey":"employee_code"},
                  {"type":"TextInput","id":"emp_name","label":"Name","stateKey":"full_name"},
                  {"type":"Button","id":"add_btn","label":"Add","action":"sql_write_w1"},
                  {"type":"Button","id":"del_btn","label":"Delete","action":"sql_write_w2"},
                  {"type":"Table","id":"sql_tbl_q1","columns":[["employee_code","s"],["full_name","s"]],"rows":[]}
                ]}}
                """;
        String compactJson = """
                {"v":1,"r":{"t":"card","id":"root","c":[
                  {"t":"inp","id":"emp_code","l":"Code","k":"employee_code"},
                  {"t":"inp","id":"emp_name","l":"Name","k":"full_name"},
                  {"t":"btn","id":"add_btn","l":"Add","act":"sql_write_w1"},
                  {"t":"btn","id":"del_btn","l":"Delete","act":"sql_write_w2"},
                  {"t":"tbl","id":"sql_tbl_q1","cols":[["employee_code","s"],["full_name","s"]],"rw":[]}
                ]}}
                """;
        ChatMessage uiMsg = messageRepository.saveAndFlush(
                ChatMessage.createUiMessage(session, "HR", compactJson, now, userMsg.getId())
        );
        surfaceRepository.saveAndFlush(
                UiSurface.createInitial(uiMsg.getId(), sessionId, docJson, "{}", now)
        );
        sqlQueryRecordRepository.saveAndFlush(
                SqlQueryRecord.create(
                        uiMsg.getId(),
                        "q1",
                        sessionId,
                        "SELECT employee_code, full_name FROM employee_records ORDER BY id",
                        "HR",
                        now,
                        "hr"
                )
        );
        sqlWriteActionRecordRepository.saveAndFlush(
                SqlWriteActionRecord.create(
                        uiMsg.getId(),
                        "w1",
                        sessionId,
                        "hr",
                        "INSERT INTO employee_records (employee_code, full_name, department, job_title, level, base_salary, bonus, performance_score, remaining_leave_days, employment_type, is_remote, employment_status, joined_at) VALUES (:employee_code, :full_name, 'Engineering', 'Engineer', 'Mid', 2000.00, 0, 4.00, 12, 'FULL_TIME', false, 'ACTIVE', '2026-12-06')",
                        List.of("employee_code", "full_name"),
                        now
                )
        );
        sqlWriteActionRecordRepository.saveAndFlush(
                SqlWriteActionRecord.create(
                        uiMsg.getId(),
                        "w2",
                        sessionId,
                        "hr",
                        "DELETE FROM employee_records WHERE employee_code = :employee_code",
                        List.of("employee_code"),
                        now
                )
        );

        // S1: missing required parameter fails before touching DB
        HttpHeaders badHeaders = new HttpHeaders();
        badHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<UiErrorResponse> missingParamResp = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsg.getId() + "/actions",
                new HttpEntity<>(new SubmitUiActionRequest("del_btn", Map.of()), badHeaders),
                UiErrorResponse.class
        );
        assertThat(missingParamResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(missingParamResp.getBody().code()).isEqualTo("INVALID_UI_REQUEST");

        // Happy path INSERT + auto-refresh Table patch
        HttpHeaders insertHeaders = new HttpHeaders();
        insertHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<ChatMessageResponse> insertResp = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsg.getId() + "/actions",
                new HttpEntity<>(new SubmitUiActionRequest("add_btn", Map.of("employee_code", "EMP-999", "full_name", "Test Temp")), insertHeaders),
                ChatMessageResponse.class
        );
        assertThat(insertResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(insertResp.getBody().content()).contains("1 row(s) affected");
        assertThat(insertResp.getBody().patch()).isNotNull();
        assertThat(insertResp.getBody().patch().uiPatch()).isNotEmpty();

        // Happy path DELETE + auto-refresh Table patch
        HttpHeaders delHeaders = new HttpHeaders();
        delHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<ChatMessageResponse> delResp = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsg.getId() + "/actions",
                new HttpEntity<>(new SubmitUiActionRequest("del_btn", Map.of("employee_code", "EMP-999")), delHeaders),
                ChatMessageResponse.class
        );
        assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(delResp.getBody().content()).contains("1 row(s) affected");
        assertThat(delResp.getBody().patch()).isNotNull();
        assertThat(delResp.getBody().patch().uiPatch()).isNotEmpty();
    }
}
