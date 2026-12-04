package com.a2ui.springboot.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse.StatePatchDto;
import com.a2ui.springboot.dto.UiSurfaceSnapshotResponse;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.service.A2uiLogScope;
import com.a2ui.springboot.service.A2uiLogService;
import com.a2ui.springboot.service.InvalidUiActionException;
import com.a2ui.springboot.service.InvalidUiPatchException;
import com.a2ui.springboot.service.LlmException;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import com.a2ui.springboot.service.SurfaceRevisionConflictException;
import com.a2ui.springboot.service.UiActionAlreadySubmittedException;
import com.a2ui.springboot.service.UiActionService;
import com.a2ui.springboot.service.UiActionTargetGoneException;
import com.a2ui.springboot.service.UiGenerationService;
import com.a2ui.springboot.service.UiSurfaceService;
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

@WebMvcTest(controllers = UiGenerationController.class)
class UiGenerationControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UiGenerationService generationService;

    @MockitoBean
    private UiActionService actionService;

    @MockitoBean
    private UiSurfaceService surfaceService;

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
    void returns201ForValidUiGenerationAndMapsLlmErrorsSafely() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID uid = UUID.randomUUID();
        UUID aid = UUID.randomUUID();

        GenerateUiResponse response = new GenerateUiResponse(
                new ChatMessageResponse(uid, sid, ChatMessageSender.USER, "Tạo form", Instant.now()),
                new ChatMessageResponse(
                        aid,
                        sid,
                        ChatMessageSender.ASSISTANT,
                        "Form",
                        Instant.now(),
                        ChatMessageKind.UI,
                        uid,
                        mapper.readTree("{\"version\":\"0.1\",\"root\":{\"type\":\"Divider\"}}")
                )
        );

        when(generationService.generate(eq(sid), eq("Tạo form"), eq("key-1"), any())).thenReturn(response);

        mockMvc.perform(post("/api/chat-sessions/{sid}/ui-generations", sid)
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"Tạo form\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assistantMessage.kind").value("UI"))
                .andExpect(jsonPath("$.assistantMessage.uiPayload.root.type").value("Divider"));

        when(generationService.generate(eq(sid), eq("key missing"), eq("key-2"), any()))
                .thenThrow(new LlmException(ErrorCode.NOT_CONFIGURED, "secret-sk-123"));

        mockMvc.perform(post("/api/chat-sessions/{sid}/ui-generations", sid)
                        .header("Idempotency-Key", "key-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"key missing\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("LLM_NOT_CONFIGURED"))
                .andExpect(content().string(not(containsString("secret-sk-123"))));

        when(generationService.generate(eq(sid), eq("rate"), eq("key-3"), any()))
                .thenThrow(new LlmException(ErrorCode.RATE_LIMITED, "429", 15, null));

        mockMvc.perform(post("/api/chat-sessions/{sid}/ui-generations", sid)
                        .header("Idempotency-Key", "key-3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"rate\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "15"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));

        when(generationService.generate(eq(sid), eq("timeout"), eq("key-4"), any()))
                .thenThrow(new LlmException(ErrorCode.TIMEOUT, "timeout"));

        mockMvc.perform(post("/api/chat-sessions/{sid}/ui-generations", sid)
                        .header("Idempotency-Key", "key-4")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"timeout\"}"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("LLM_TIMEOUT"));
    }

    @Test
    void mapsActionValidationAndConflictErrors() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID mid = UUID.randomUUID();

        when(actionService.submitAction(eq(sid), eq(mid), any(), eq("a1"), any()))
                .thenThrow(new InvalidUiActionException("Unknown buttonId"));

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/actions", sid, mid)
                        .header("Idempotency-Key", "a1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buttonId\":\"bad\",\"values\":{}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_UI_REQUEST"));

        when(actionService.submitAction(eq(sid), eq(mid), any(), eq("a2"), any()))
                .thenThrow(new UiActionAlreadySubmittedException("Already submitted"));

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/actions", sid, mid)
                        .header("Idempotency-Key", "a2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buttonId\":\"ok\",\"values\":{}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_SUBMITTED"));

        when(actionService.submitAction(eq(sid), eq(mid), any(), eq("a3"), any()))
                .thenThrow(new UiActionTargetGoneException("Button removed"));

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/actions", sid, mid)
                        .header("Idempotency-Key", "a3")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"buttonId\":\"ok\",\"values\":{}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACTION_TARGET_GONE"));
    }

    @Test
    void supportsUiEditsStateUpdatesSurfaceSnapshotAndConflictOrPatchErrors() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID mid = UUID.randomUUID();

        UiPatchEnvelopeResponse editEnv = new UiPatchEnvelopeResponse(
                mid,
                0L,
                1L,
                null,
                List.of(mapper.readTree("{\"op\":\"updateProps\",\"id\":\"badge_1\",\"props\":{\"l\":\"OFF\"}}")),
                null
        );
        when(surfaceService.editUi(eq(sid), eq(mid), any(), eq("ed-1"), any())).thenReturn(editEnv);

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/ui-edits", sid, mid)
                        .header("Idempotency-Key", "ed-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"Đổi badge sang OFF\",\"baseRevision\":0,\"targetId\":\"badge_1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fromRevision").value(0))
                .andExpect(jsonPath("$.toRevision").value(1))
                .andExpect(jsonPath("$.uiPatch[0].op").value("updateProps"));

        UiPatchEnvelopeResponse stateEnv = new UiPatchEnvelopeResponse(
                mid,
                1L,
                2L,
                new StatePatchDto(Map.of("lamp", "off"), List.of()),
                null,
                null
        );
        when(surfaceService.updateState(eq(sid), eq(mid), any(), eq("st-1"), any())).thenReturn(stateEnv);

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/state-updates", sid, mid)
                        .header("Idempotency-Key", "st-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseRevision\":1,\"statePatch\":{\"lamp\":\"off\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.toRevision").value(2))
                .andExpect(jsonPath("$.statePatch.set.lamp").value("off"));

        when(surfaceService.getSnapshot(sid, mid)).thenReturn(new UiSurfaceSnapshotResponse(
                mid,
                2L,
                mapper.readTree("{\"v\":1,\"r\":{\"t\":\"txt\",\"b\":\"lamp\"}}"),
                Map.of("lamp", "off")
        ));

        mockMvc.perform(get("/api/chat-sessions/{sid}/messages/{mid}/surface", sid, mid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.revision").value(2))
                .andExpect(jsonPath("$.state.lamp").value("off"));

        when(surfaceService.editUi(eq(sid), eq(mid), any(), eq("ed-stale"), any()))
                .thenThrow(new SurfaceRevisionConflictException("Revision conflict", 2L));

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/ui-edits", sid, mid)
                        .header("Idempotency-Key", "ed-stale")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"Sửa\",\"baseRevision\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SURFACE_REVISION_CONFLICT"))
                .andExpect(jsonPath("$.currentRevision").value(2));

        when(surfaceService.editUi(eq(sid), eq(mid), any(), eq("ed-bad"), any()))
                .thenThrow(new InvalidUiPatchException("Target node not found"));

        mockMvc.perform(post("/api/chat-sessions/{sid}/messages/{mid}/ui-edits", sid, mid)
                        .header("Idempotency-Key", "ed-bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prompt\":\"Sửa\",\"baseRevision\":2}"))
                .andExpect(status().is(422))
                .andExpect(jsonPath("$.code").value("INVALID_UI_PATCH"));
    }
}
