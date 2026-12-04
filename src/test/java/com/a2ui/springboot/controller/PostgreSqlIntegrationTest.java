package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.metamodel.EntityType;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class PostgreSqlIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private Environment environment;

    @Autowired
    private ChatSessionRepository sessionRepository;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Autowired
    private UiSurfaceRepository surfaceRepository;

    @Autowired
    private UiPatchLogRepository patchLogRepository;

    @AfterEach
    void cleanup() {
        patchLogRepository.deleteAllInBatch();
        surfaceRepository.deleteAllInBatch();
        messageRepository.deleteAllInBatch();
        sessionRepository.deleteAllInBatch();
    }

    @Test
    void postgresConnectionUsesNonSuperuserAndJpaMetamodelHasOnlyChatEntities() {
        Boolean isSuper = jdbcTemplate.queryForObject(
                "SELECT rolsuper FROM pg_roles WHERE rolname = current_user",
                Boolean.class
        );
        assertThat(isSuper).isFalse();

        Set<String> entityNames = entityManagerFactory.getMetamodel().getEntities().stream()
                .map(EntityType::getName)
                .collect(Collectors.toSet());
        assertThat(entityNames).containsExactlyInAnyOrder(
                "ChatSession", "ChatMessage", "A2uiLog", "UiSurface", "UiPatchLog"
        );
    }

    @Test
    void swaggerOpenApiEndpointsAreExposedWithoutHealthOrActuator() {
        ResponseEntity<String> docs = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(docs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(docs.getBody()).contains("/api/chat-sessions");
        assertThat(docs.getBody()).contains("\"title\":\"A2UI Spring Boot\"");
        assertThat(docs.getBody())
                .doesNotContain("A2UI Backend")
                .doesNotContain("A2UI Spring Boot API")
                .doesNotContain("/api/health")
                .doesNotContain("/actuator");

        ResponseEntity<String> swaggerUi = restTemplate.getForEntity("/swagger-ui/index.html", String.class);
        assertThat(swaggerUi.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(swaggerUi.getBody()).contains("Swagger UI");
    }

    @Test
    void concurrentSessionReadsDoNotExhaustConnectionPool() {
        List<CompletableFuture<ResponseEntity<String>>> futures = IntStream.range(0, 8)
                .mapToObj(i -> CompletableFuture.supplyAsync(
                        () -> restTemplate.getForEntity("/api/chat-sessions?page=0&size=1", String.class)))
                .toList();

        for (CompletableFuture<ResponseEntity<String>> future : futures) {
            ResponseEntity<String> res = future.join();
            assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(res.getBody()).contains("\"content\"").contains("\"page\"");
        }
    }

    @Test
    void healthAndActuatorEndpointsAreRemovedAndReturn404() {
        for (String removedPath : List.of("/api/health", "/actuator", "/actuator/health", "/actuator/info", "/actuator/env")) {
            ResponseEntity<String> resp = restTemplate.getForEntity(removedPath, String.class);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        }
    }

    @Test
    void swaggerDoesNotReflectUntrustedForwardedHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-Host", "evil.example.com");
        headers.set("X-Forwarded-Prefix", "/evil");

        ResponseEntity<String> docs = restTemplate.exchange(
                "/v3/api-docs",
                HttpMethod.GET,
                new HttpEntity<>(headers),
                String.class
        );
        assertThat(docs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(docs.getBody())
                .doesNotContain("evil.example.com")
                .doesNotContain("/evil");
    }

    @Test
    void defaultSpringErrorHandlingAndConfigDoNotLeakDetails() {
        assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isNull();
        assertThat(environment.getProperty("server.error.include-stacktrace")).isEqualTo("never");

        ResponseEntity<String> badParam = restTemplate.getForEntity("/api/chat-sessions?page=-1", String.class);
        assertThat(badParam.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badParam.getBody())
                .doesNotContain("HandlerMethodValidationException")
                .doesNotContain("stackTrace");

        ResponseEntity<String> missingEndpoint = restTemplate.getForEntity("/api/does-not-exist", String.class);
        assertThat(missingEndpoint.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missingEndpoint.getBody())
                .doesNotContain("NoResourceFoundException")
                .doesNotContain("stackTrace");
    }

    @Test
    void persistsAndPatchesUiSurfaceStateReloadsLatestAndRejectsStaleRevision() throws Exception {
        HttpHeaders jsonHeaders = new HttpHeaders();
        jsonHeaders.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);

        ResponseEntity<String> sessionResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new HttpEntity<>("{\"title\":\"Surface E2E\"}", jsonHeaders),
                String.class
        );
        assertThat(sessionResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        tools.jackson.databind.ObjectMapper mapper = new tools.jackson.databind.ObjectMapper();
        String sessionId = mapper.readTree(sessionResp.getBody()).path("id").asString();

        java.util.UUID sid = java.util.UUID.fromString(sessionId);
        java.util.UUID userMsgId = java.util.UUID.randomUUID();
        String initialDoc = """
                {"v":1,"st":{"lamp":"on"},"r":{"t":"card","id":"c1","c":[
                  {"t":"tag","id":"b1","b":"lamp","m":{"on":"ON","off":"OFF"},"tn":"s"},
                  {"t":"sw","id":"sw1","l":"Lamp","val":true,"k":"lamp"},
                  {"t":"btn","id":"go_btn","l":"Save","act":"save_cfg","onc":true}
                ]}}
                """;
        // Insert UI message directly into PostgreSQL to test lazy backfill + real JPA/PESSIMISTIC_WRITE + reload
        java.util.UUID uiMsgId = java.util.UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO chat_message (id, session_id, sender, kind, content, payload, source_message_id, created_at) "
                        + "VALUES (?, ?, 'ASSISTANT', 'UI', 'Control', CAST(? AS jsonb), ?, now())",
                uiMsgId,
                sid,
                initialDoc,
                userMsgId
        );

        // 1. Direct state update (flips lamp on -> off without touching UI tree)
        HttpHeaders stateHeaders = new HttpHeaders();
        stateHeaders.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        stateHeaders.set("Idempotency-Key", "pg-st-1");
        ResponseEntity<String> stateRes = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsgId + "/state-updates",
                new HttpEntity<>("{\"baseRevision\":0,\"statePatch\":{\"lamp\":\"off\"}}", stateHeaders),
                String.class
        );
        assertThat(stateRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(mapper.readTree(stateRes.getBody()).path("toRevision").asLong()).isEqualTo(1L);

        // 2. Stale revision -> 409 SURFACE_REVISION_CONFLICT with currentRevision=1
        HttpHeaders staleHeaders = new HttpHeaders();
        staleHeaders.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        staleHeaders.set("Idempotency-Key", "pg-st-stale");
        ResponseEntity<String> staleRes = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsgId + "/state-updates",
                new HttpEntity<>("{\"baseRevision\":0,\"statePatch\":{\"lamp\":\"on\"}}", staleHeaders),
                String.class
        );
        assertThat(staleRes.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(mapper.readTree(staleRes.getBody()).path("code").asString()).isEqualTo("SURFACE_REVISION_CONFLICT");
        assertThat(mapper.readTree(staleRes.getBody()).path("currentRevision").asLong()).isEqualTo(1L);

        // 3. Button.once action locks button with uiPatch disabled:true and increments revision to 2
        HttpHeaders actHeaders = new HttpHeaders();
        actHeaders.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        actHeaders.set("Idempotency-Key", "pg-act-1");
        ResponseEntity<String> actRes = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsgId + "/actions",
                new HttpEntity<>("{\"buttonId\":\"go_btn\",\"values\":{\"lamp\":false},\"baseRevision\":1}", actHeaders),
                String.class
        );
        assertThat(actRes.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        tools.jackson.databind.JsonNode actJson = mapper.readTree(actRes.getBody());
        assertThat(actJson.path("surfaceRevision").asLong()).isEqualTo(2L);
        assertThat(actJson.path("patch").path("uiPatch").get(0).path("props").path("dis").asBoolean()).isTrue();

        // 4. Reload GET /messages & GET /surface return identical latest snapshot (rev 2, lamp=false)
        ResponseEntity<String> snapRes = restTemplate.getForEntity(
                "/api/chat-sessions/" + sessionId + "/messages/" + uiMsgId + "/surface",
                String.class
        );
        assertThat(snapRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(mapper.readTree(snapRes.getBody()).path("revision").asLong()).isEqualTo(2L);
        assertThat(mapper.readTree(snapRes.getBody()).path("state").path("lamp").asBoolean()).isFalse();

        ResponseEntity<String> listRes = restTemplate.getForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                String.class
        );
        assertThat(listRes.getStatusCode()).isEqualTo(HttpStatus.OK);
        tools.jackson.databind.JsonNode listJson = mapper.readTree(listRes.getBody());
        assertThat(listJson.get(0).path("surfaceRevision").asLong()).isEqualTo(2L);
        assertThat(listJson.get(0).path("surfaceState").path("lamp").asBoolean()).isFalse();
    }
}
