package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.CreateChatSessionRequest;
import com.a2ui.springboot.dto.DatabaseInfoResponse;
import com.a2ui.springboot.dto.ExecuteSqlRequest;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.dto.UiErrorResponse;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.SqlQueryRecordRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.SchemaIntrospectionService;
import com.a2ui.springboot.service.UserDatabaseRegistry;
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
    private UiPatchLogRepository patchLogRepository;

    @Autowired
    private UiSurfaceRepository surfaceRepository;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Autowired
    private ChatSessionRepository sessionRepository;

    @AfterEach
    void cleanup() {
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
}
