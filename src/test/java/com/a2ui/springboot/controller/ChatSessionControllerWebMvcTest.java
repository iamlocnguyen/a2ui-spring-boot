package com.a2ui.springboot.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.ChatSessionResponse;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.service.ChatSessionNotFoundException;
import com.a2ui.springboot.entity.ChatSessionStatus;
import com.a2ui.springboot.service.ChatSessionService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = ChatSessionController.class)
class ChatSessionControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ChatSessionService service;

    @Test
    void createWithEmptyBodyReturns201AndLocationHeader() throws Exception {
        UUID id = UUID.fromString("11111111-1111-1111-1111-111111111111");
        Instant now = Instant.parse("2026-11-30T15:00:00Z");
        ChatSessionResponse dto = new ChatSessionResponse(
                id, "Phiên chat mới", ChatSessionStatus.OPEN, now, now, null);

        when(service.open(isNull(), isNull()))
                .thenReturn(new ChatSessionService.OpenResult(dto, true));

        mockMvc.perform(post("/api/chat-sessions"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/chat-sessions/" + id))
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.closedAt").doesNotExist());
    }

    @Test
    void createIdempotentReplayReturns200() throws Exception {
        UUID id = UUID.fromString("22222222-2222-2222-2222-222222222222");
        UUID idemKey = UUID.fromString("33333333-3333-3333-3333-333333333333");
        Instant now = Instant.parse("2026-11-30T15:00:00Z");
        ChatSessionResponse dto = new ChatSessionResponse(
                id, "Phiên chat mới", ChatSessionStatus.OPEN, now, now, null);

        when(service.open(isNull(), eq(idemKey)))
                .thenReturn(new ChatSessionService.OpenResult(dto, false));

        mockMvc.perform(post("/api/chat-sessions")
                        .header("Idempotency-Key", idemKey.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id.toString()));
    }

    @Test
    void listAndGetAndCloseReturnExpectedDtos() throws Exception {
        UUID id = UUID.fromString("44444444-4444-4444-4444-444444444444");
        Instant now = Instant.parse("2026-11-30T15:00:00Z");
        ChatSessionResponse openDto = new ChatSessionResponse(
                id, "Demo", ChatSessionStatus.OPEN, now, now, null);
        ChatSessionResponse closedDto = new ChatSessionResponse(
                id, "Demo", ChatSessionStatus.CLOSED, now, now, now);

        when(service.list(0, 20))
                .thenReturn(new PageImpl<>(List.of(openDto), PageRequest.of(0, 20), 1));
        when(service.get(id)).thenReturn(openDto);
        when(service.close(id)).thenReturn(closedDto);

        mockMvc.perform(get("/api/chat-sessions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(id.toString()));

        mockMvc.perform(get("/api/chat-sessions/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("Demo"));

        mockMvc.perform(patch("/api/chat-sessions/{id}/close", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));
    }

    @Test
    void rejectBlankTooLongAndControlCharsInTitleWithoutCallingService() throws Exception {
        for (String payload : List.of(
                "{\"title\":\"\"}",
                "{\"title\":\"   \"}",
                "{\"title\":\"" + "a".repeat(121) + "\"}",
                "{\"title\":\"bad\\ntitle\"}",
                "{\"title\":\"bad\\u0000title\"}"
        )) {
            mockMvc.perform(post("/api/chat-sessions")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isBadRequest());
        }

        verifyNoInteractions(service);
    }

    @Test
    void rejectMalformedJsonInvalidUuidAndOutOfBoundsPagination() throws Exception {
        mockMvc.perform(post("/api/chat-sessions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/chat-sessions")
                        .header("Idempotency-Key", "not-a-uuid"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/chat-sessions/not-a-uuid"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/chat-sessions").param("page", "-1"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/chat-sessions").param("size", "0"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/chat-sessions").param("size", "51"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(service);
    }

    @Test
    void notFoundAndConflictDoNotLeakInternalConstraintsOrIds() throws Exception {
        UUID missingId = UUID.fromString("55555555-5555-5555-5555-555555555555");
        when(service.get(missingId)).thenThrow(new ChatSessionNotFoundException(missingId));

        mockMvc.perform(get("/api/chat-sessions/{id}", missingId))
                .andExpect(status().isNotFound())
                .andExpect(content().string(""));

        when(service.close(missingId)).thenThrow(new ChatSessionNotFoundException(missingId));
        mockMvc.perform(patch("/api/chat-sessions/{id}/close", missingId))
                .andExpect(status().isNotFound())
                .andExpect(content().string(""));

        doThrow(new ChatSessionAlreadyClosedException(missingId)).when(service).close(missingId);
        mockMvc.perform(patch("/api/chat-sessions/{id}/close", missingId))
                .andExpect(status().isConflict())
                .andExpect(content().string(""));

        UUID optId = UUID.fromString("66666666-6666-6666-6666-666666666666");
        when(service.close(optId)).thenThrow(new ObjectOptimisticLockingFailureException("ChatSession", optId));
        mockMvc.perform(patch("/api/chat-sessions/{id}/close", optId))
                .andExpect(status().isConflict())
                .andExpect(content().string(""));

        when(service.open(any(), any())).thenThrow(
                new DataIntegrityViolationException("ERROR: duplicate key value violates unique constraint \"uk_secret_name\""));
        mockMvc.perform(post("/api/chat-sessions"))
                .andExpect(status().isConflict())
                .andExpect(content().string(not(containsString("uk_secret_name"))));
    }

    @Test
    void corsPreflightAllowsIdempotencyKeyForLocalOriginsAndRejectsInvalidOriginOrHeader() throws Exception {
        mockMvc.perform(options("/api/chat-sessions")
                        .header("Origin", "http://localhost:8081")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type,idempotency-key"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:8081"))
                .andExpect(header().string("Access-Control-Allow-Headers", containsString("idempotency-key")));

        mockMvc.perform(options("/api/chat-sessions")
                        .header("Origin", "https://evil.example")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "content-type,idempotency-key"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        mockMvc.perform(options("/api/chat-sessions")
                        .header("Origin", "http://127.0.0.1:8081")
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers", "x-forbidden-header"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        verifyNoInteractions(service);
    }
}
