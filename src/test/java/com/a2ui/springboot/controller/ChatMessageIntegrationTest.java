package com.a2ui.springboot.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.dto.SendChatMessageRequest;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.util.List;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class ChatMessageIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ChatMessageRepository messageRepository;

    @Autowired
    private ChatSessionRepository sessionRepository;

    @AfterEach
    void cleanup() {
        messageRepository.deleteAllInBatch();
        sessionRepository.deleteAllInBatch();
    }

    private UUID openSession() {
        ResponseEntity<ChatSessionResponse> resp = restTemplate.postForEntity(
                "/api/chat-sessions", null, ChatSessionResponse.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(resp.getBody()).isNotNull();
        return resp.getBody().id();
    }

    @Test
    void sendAndListMessagesEndToEndOnPostgres() {
        UUID sessionId = openSession();

        ResponseEntity<ChatMessageResponse> m1 = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                new SendChatMessageRequest("  Xin chào  "),
                ChatMessageResponse.class
        );
        assertThat(m1.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(m1.getBody()).isNotNull();
        assertThat(m1.getBody().content()).isEqualTo("Xin chào");
        assertThat(m1.getBody().sender()).isEqualTo(ChatMessageSender.USER);

        ResponseEntity<ChatMessageResponse> m2 = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                new SendChatMessageRequest("<script>alert(1)</script>"),
                ChatMessageResponse.class
        );
        assertThat(m2.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<ChatMessageResponse[]> list = restTemplate.getForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                ChatMessageResponse[].class
        );
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list.getBody()).hasSize(2);
        assertThat(list.getBody()[0].content()).isEqualTo("Xin chào");
        assertThat(list.getBody()[1].content()).isEqualTo("<script>alert(1)</script>");
    }

    @Test
    void rejectInvalidContentWithoutPersisting() {
        UUID sessionId = openSession();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        for (String payload : List.of(
                "{}",
                "{\"content\":\"   \"}",
                "{\"content\":\"" + "a".repeat(2001) + "\"}",
                "{\"content\":\"bad\\u0000null\"}",
                "{broken-json"
        )) {
            ResponseEntity<String> resp = restTemplate.postForEntity(
                    "/api/chat-sessions/" + sessionId + "/messages",
                    new HttpEntity<>(payload, headers),
                    String.class
            );
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        }

        assertThat(messageRepository.count()).isZero();
    }

    @Test
    void closedSessionBlocksSendWith409ButAllowsReadingHistoryAndMissingReturns404() {
        UUID sessionId = openSession();
        restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                new SendChatMessageRequest("Tin trước khi đóng"),
                ChatMessageResponse.class
        );

        restTemplate.exchange(
                "/api/chat-sessions/" + sessionId + "/close",
                HttpMethod.PATCH,
                HttpEntity.EMPTY,
                ChatSessionResponse.class
        );

        ResponseEntity<String> sendClosed = restTemplate.postForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                new SendChatMessageRequest("Tin sau khi đóng"),
                String.class
        );
        assertThat(sendClosed.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(messageRepository.count()).isEqualTo(1L);

        ResponseEntity<ChatMessageResponse[]> listClosed = restTemplate.getForEntity(
                "/api/chat-sessions/" + sessionId + "/messages",
                ChatMessageResponse[].class
        );
        assertThat(listClosed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listClosed.getBody()).hasSize(1);

        ResponseEntity<String> missing = restTemplate.getForEntity(
                "/api/chat-sessions/" + UUID.randomUUID() + "/messages",
                String.class
        );
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
