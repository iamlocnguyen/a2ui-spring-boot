package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.CreateChatSessionRequest;
import com.a2ui.springboot.entity.ChatSessionStatus;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.service.ChatSessionService;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
class ChatSessionIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ChatSessionRepository repository;

    @AfterEach
    void cleanup() {
        repository.deleteAllInBatch();
    }

    @Test
    void openGetListAndCloseSessionEndToEndOnPostgres() {
        ResponseEntity<ChatSessionResponse> createdDefault = restTemplate.postForEntity(
                "/api/chat-sessions",
                null,
                ChatSessionResponse.class
        );
        assertThat(createdDefault.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(createdDefault.getBody()).isNotNull();
        assertThat(createdDefault.getBody().title()).isEqualTo(ChatSessionService.DEFAULT_TITLE);
        assertThat(createdDefault.getBody().status()).isEqualTo(ChatSessionStatus.OPEN);

        ResponseEntity<ChatSessionResponse> createdCustom = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest("  Phiên custom 120 max  "),
                ChatSessionResponse.class
        );
        assertThat(createdCustom.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(createdCustom.getBody()).isNotNull();
        assertThat(createdCustom.getBody().title()).isEqualTo("Phiên custom 120 max");

        UUID customId = createdCustom.getBody().id();
        ResponseEntity<ChatSessionResponse> fetched = restTemplate.getForEntity(
                "/api/chat-sessions/" + customId,
                ChatSessionResponse.class
        );
        assertThat(fetched.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fetched.getBody()).isNotNull();
        assertThat(fetched.getBody().id()).isEqualTo(customId);

        ResponseEntity<String> listJson = restTemplate.getForEntity(
                "/api/chat-sessions?page=0&size=10",
                String.class
        );
        assertThat(listJson.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listJson.getBody()).contains("\"content\"").contains("\"page\"").contains(customId.toString());

        ResponseEntity<ChatSessionResponse> closed = restTemplate.exchange(
                "/api/chat-sessions/" + customId + "/close",
                HttpMethod.PATCH,
                HttpEntity.EMPTY,
                ChatSessionResponse.class
        );
        assertThat(closed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(closed.getBody()).isNotNull();
        assertThat(closed.getBody().status()).isEqualTo(ChatSessionStatus.CLOSED);
        assertThat(closed.getBody().closedAt()).isNotNull();

        ResponseEntity<String> closeAgain = restTemplate.exchange(
                "/api/chat-sessions/" + customId + "/close",
                HttpMethod.PATCH,
                HttpEntity.EMPTY,
                String.class
        );
        assertThat(closeAgain.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void maxLength120AndXssLikeTitleAreAcceptedAsSafeJsonData() {
        String maxTitle = "x".repeat(120);
        ResponseEntity<ChatSessionResponse> maxResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest(maxTitle),
                ChatSessionResponse.class
        );
        assertThat(maxResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(maxResp.getBody()).isNotNull();
        assertThat(maxResp.getBody().title()).hasSize(120);

        String scriptTitle = "<script>alert(1)</script>";
        ResponseEntity<ChatSessionResponse> scriptResp = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest(scriptTitle),
                ChatSessionResponse.class
        );
        assertThat(scriptResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(scriptResp.getBody()).isNotNull();
        assertThat(scriptResp.getBody().title()).isEqualTo(scriptTitle);
    }

    @Test
    void concurrentRequestsWithSameIdempotencyKeyCreateOnlyOneSession() {
        UUID idemKey = UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", idemKey.toString());

        List<CompletableFuture<ResponseEntity<ChatSessionResponse>>> futures = IntStream.range(0, 8)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> restTemplate.postForEntity(
                        "/api/chat-sessions",
                        new HttpEntity<>(new CreateChatSessionRequest("Concurrent"), headers),
                        ChatSessionResponse.class)))
                .toList();

        List<ResponseEntity<ChatSessionResponse>> responses = futures.stream()
                .map(CompletableFuture::join)
                .toList();

        Set<UUID> returnedIds = responses.stream()
                .map(r -> {
                    assertThat(r.getStatusCode().is2xxSuccessful()).isTrue();
                    assertThat(r.getBody()).isNotNull();
                    return r.getBody().id();
                })
                .collect(Collectors.toSet());

        assertThat(returnedIds).hasSize(1);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void concurrentCloseRequestsAllowOnlyOneWinner() {
        ResponseEntity<ChatSessionResponse> created = restTemplate.postForEntity(
                "/api/chat-sessions",
                new CreateChatSessionRequest("Race Close"),
                ChatSessionResponse.class
        );
        UUID id = created.getBody().id();

        List<CompletableFuture<ResponseEntity<String>>> futures = IntStream.range(0, 4)
                .mapToObj(i -> CompletableFuture.supplyAsync(() -> restTemplate.exchange(
                        "/api/chat-sessions/" + id + "/close",
                        HttpMethod.PATCH,
                        HttpEntity.EMPTY,
                        String.class)))
                .toList();

        List<HttpStatus> statuses = futures.stream()
                .map(f -> HttpStatus.valueOf(f.join().getStatusCode().value()))
                .toList();

        long okCount = statuses.stream().filter(s -> s == HttpStatus.OK).count();
        long conflictCount = statuses.stream().filter(s -> s == HttpStatus.CONFLICT).count();
        assertThat(okCount).isEqualTo(1);
        assertThat(conflictCount).isEqualTo(3);
    }

    @Test
    void swaggerDocsExposeChatSessionEndpoints() {
        ResponseEntity<String> docs = restTemplate.getForEntity("/v3/api-docs", String.class);
        assertThat(docs.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(docs.getBody())
                .contains("/api/chat-sessions")
                .contains("/api/chat-sessions/{id}/close");
    }
}
