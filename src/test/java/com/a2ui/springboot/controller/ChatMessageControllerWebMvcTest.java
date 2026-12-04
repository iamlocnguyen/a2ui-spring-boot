package com.a2ui.springboot.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.service.ChatMessageService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = ChatMessageController.class)
class ChatMessageControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ChatMessageService service;

    @Test
    void sendReturns201AndListReturns200() throws Exception {
        UUID sessionId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID messageId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        Instant now = Instant.parse("2026-12-01T04:00:00Z");
        ChatMessageResponse dto = new ChatMessageResponse(
                messageId, sessionId, ChatMessageSender.USER, "Xin chào", now);

        when(service.send(eq(sessionId), eq("Xin chào"))).thenReturn(dto);
        when(service.list(sessionId)).thenReturn(List.of(dto));

        mockMvc.perform(post("/api/chat-sessions/{sessionId}/messages", sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Xin chào\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/chat-sessions/" + sessionId + "/messages/" + messageId))
                .andExpect(jsonPath("$.sender").value("USER"))
                .andExpect(jsonPath("$.content").value("Xin chào"));

        mockMvc.perform(get("/api/chat-sessions/{sessionId}/messages", sessionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(messageId.toString()));
    }

    @Test
    void rejectInvalidInputsAndMediaTypeBeforeCallingService() throws Exception {
        UUID sessionId = UUID.fromString("11111111-1111-1111-1111-111111111111");

        for (String payload : List.of(
                "{}",
                "{\"content\":\"\"}",
                "{\"content\":\"   \"}",
                "{\"content\":\"" + "a".repeat(2001) + "\"}",
                "{\"content\":\"bad\\u0000text\"}",
                "{bad-json"
        )) {
            mockMvc.perform(post("/api/chat-sessions/{sessionId}/messages", sessionId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest());
        }

        mockMvc.perform(post("/api/chat-sessions/not-a-uuid/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"hi\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/chat-sessions/{sessionId}/messages", sessionId)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("hi"))
                .andExpect(status().isUnsupportedMediaType());

        verifyNoInteractions(service);
    }

    @Test
    void mapNotFoundAndClosedConflictSafely() throws Exception {
        UUID sessionId = UUID.fromString("44444444-4444-4444-4444-444444444444");

        when(service.send(sessionId, "missing")).thenThrow(new ChatSessionNotFoundException(sessionId));
        when(service.send(sessionId, "closed")).thenThrow(new ChatSessionAlreadyClosedException(sessionId));

        mockMvc.perform(post("/api/chat-sessions/{sessionId}/messages", sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"missing\"}"))
                .andExpect(status().isNotFound())
                .andExpect(content().string(not(containsString("Exception"))));

        mockMvc.perform(post("/api/chat-sessions/{sessionId}/messages", sessionId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"closed\"}"))
                .andExpect(status().isConflict());
    }
}
