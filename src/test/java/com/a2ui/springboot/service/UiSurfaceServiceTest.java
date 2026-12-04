package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.a2ui.springboot.dto.EditUiSurfaceRequest;
import com.a2ui.springboot.dto.StateUpdateRequest;
import com.a2ui.springboot.dto.UiPatchEnvelopeResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.UiPatchLog;
import com.a2ui.springboot.entity.UiPatchOrigin;
import com.a2ui.springboot.entity.UiSurface;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.repository.UiPatchLogRepository;
import com.a2ui.springboot.repository.UiSurfaceRepository;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

class UiSurfaceServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-04T09:00:00Z"), ZoneOffset.UTC);

    private ChatSessionRepository sessionRepo;
    private ChatMessageRepository messageRepo;
    private UiSurfaceRepository surfaceRepo;
    private UiPatchLogRepository patchLogRepo;
    private TransactionTemplate txTemplate;
    private LlmClient llmClient;
    private UiSurfaceService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        sessionRepo = mock(ChatSessionRepository.class);
        messageRepo = mock(ChatMessageRepository.class);
        surfaceRepo = mock(UiSurfaceRepository.class);
        patchLogRepo = mock(UiPatchLogRepository.class);
        txTemplate = mock(TransactionTemplate.class);
        llmClient = mock(LlmClient.class);

        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });

        A2uiCatalog catalog = new A2uiCatalog(List.of());
        A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(catalog);
        A2uiValidator validator = new A2uiValidator(catalog, mapper);
        A2uiPatchEngine patchEngine = new A2uiPatchEngine(catalog, validator, mapper);

        service = new UiSurfaceService(
                sessionRepo,
                messageRepo,
                surfaceRepo,
                patchLogRepo,
                txTemplate,
                llmClient,
                promptBuilder,
                validator,
                patchEngine,
                mapper,
                clock
        );
    }

    @Test
    void normalChatStateUpdateSendsOnlyStateToLlmAndUpdatesRevision() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID surfaceId = UUID.randomUUID();
        ChatSession session = ChatSession.open("State Demo", null);
        setId(session, sid);

        String compactPayload = "{\"v\":1,\"r\":{\"t\":\"col\",\"id\":\"root_col\",\"c\":[{\"t\":\"sw\",\"id\":\"lamp\",\"l\":\"Lamp\",\"val\":true}]}}";
        String canonicalDoc = "{\"version\":\"0.1\",\"root\":{\"type\":\"Column\",\"id\":\"root_col\",\"children\":[{\"type\":\"Switch\",\"id\":\"lamp\",\"label\":\"Lamp\",\"value\":true}]}}";

        ChatMessage uiMsg = ChatMessage.createUiMessage(session, "Lamp", compactPayload, clock.instant(), UUID.randomUUID());
        setId(uiMsg, surfaceId);
        UiSurface surface = UiSurface.createInitial(surfaceId, sid, canonicalDoc, "{\"lamp\":true}", clock.instant());

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(uiMsg));
        when(patchLogRepo.findBySurfaceMessageIdAndClientRequestId(surfaceId, "st-req-1")).thenReturn(Optional.empty());
        when(surfaceRepo.findBySurfaceMessageIdAndSessionId(surfaceId, sid)).thenReturn(Optional.of(surface));
        when(surfaceRepo.findForUpdate(surfaceId, sid)).thenReturn(Optional.of(surface));
        when(messageRepo.findOnceLockKeysBySurface(sid, surfaceId)).thenReturn(List.of());
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });
        when(patchLogRepo.saveAndFlush(any(UiPatchLog.class))).thenAnswer(inv -> inv.getArgument(0));
        when(surfaceRepo.saveAndFlush(any(UiSurface.class))).thenAnswer(inv -> inv.getArgument(0));

        when(llmClient.isConfigured()).thenReturn(true);
        when(llmClient.generateWithPrompts(
                argThat(sys -> sys != null && sys.contains("ONLY the flat state layer")),
                argThat(usr -> usr != null && !usr.contains("Column") && usr.contains("\"lamp\":true"))
        )).thenReturn(mapper.readTree("{\"statePatch\":{\"set\":{\"lamp\":false}}}"));

        UiPatchEnvelopeResponse res = service.updateState(
                sid,
                surfaceId,
                new StateUpdateRequest(0L, "tắt đèn đi", null, null),
                "st-req-1",
                new A2uiLogScope()
        );

        assertThat(res.fromRevision()).isZero();
        assertThat(res.toRevision()).isEqualTo(1L);
        assertThat(res.statePatch().set()).containsEntry("lamp", false);
        assertThat(res.uiPatch()).isNull();
        assertThat(res.userMessage()).isNotNull();
        assertThat(res.userMessage().content()).isEqualTo("tắt đèn đi");
        assertThat(surface.getRevision()).isEqualTo(1L);
    }

    @Test
    void editUiResolvesRootAliasOnContainerWithoutIdAndPopulatesUserMessage() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID surfaceId = UUID.randomUUID();
        ChatSession session = ChatSession.open("Root Alias Edit", null);
        setId(session, sid);

        String canonicalNoRootId = """
                {
                  "version": "0.1",
                  "root": {
                    "type": "Card",
                    "children": [
                      { "type": "Text", "text": "Flight" },
                      { "type": "Button", "id": "submit_btn", "label": "Book", "action": "book" }
                    ]
                  }
                }
                """;
        ChatMessage uiMsg = ChatMessage.createUiMessage(session, "Flight", canonicalNoRootId, clock.instant(), UUID.randomUUID());
        setId(uiMsg, surfaceId);
        UiSurface surface = UiSurface.createInitial(surfaceId, sid, canonicalNoRootId, "{}", clock.instant());

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(uiMsg));
        when(patchLogRepo.findBySurfaceMessageIdAndClientRequestId(surfaceId, "ed-root-1")).thenReturn(Optional.empty());
        when(surfaceRepo.findBySurfaceMessageIdAndSessionId(surfaceId, sid)).thenReturn(Optional.of(surface));
        when(surfaceRepo.findForUpdate(surfaceId, sid)).thenReturn(Optional.of(surface));
        when(messageRepo.findOnceLockKeysBySurface(sid, surfaceId)).thenReturn(List.of());
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });
        when(patchLogRepo.saveAndFlush(any(UiPatchLog.class))).thenAnswer(inv -> inv.getArgument(0));
        when(surfaceRepo.saveAndFlush(any(UiSurface.class))).thenAnswer(inv -> inv.getArgument(0));

        when(llmClient.isConfigured()).thenReturn(true);
        when(llmClient.generateWithPrompts(any(), any())).thenReturn(mapper.readTree("""
                {
                  "uiPatch": [
                    { "op": "insertChild", "parentId": "r", "index": 1, "node": { "t": "inp", "id": "promo_code", "l": "Promo" } },
                    { "op": "updateProps", "id": "submit_btn", "props": { "l": "Confirm Booking" } }
                  ]
                }
                """));

        UiPatchEnvelopeResponse res = service.editUi(
                sid,
                surfaceId,
                new EditUiSurfaceRequest("Add promo code", 0L, null, null),
                "ed-root-1",
                new A2uiLogScope()
        );

        assertThat(res.toRevision()).isEqualTo(1L);
        assertThat(res.userMessage()).isNotNull();
        assertThat(res.userMessage().content()).isEqualTo("/edit Add promo code");
        assertThat(res.uiPatch()).hasSize(2);
        assertThat(res.uiPatch().get(0).path("parentId").asString()).isEqualTo("root");
        assertThat(service.toSnapshot(surface).document().path("r").path("id").asString()).isEqualTo("root");
    }

    @Test
    void editUiRejectsStaleRevisionAndReplaysIdempotencyKeyWithoutCallingLlm() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID surfaceId = UUID.randomUUID();
        ChatSession session = ChatSession.open("Edit Demo", null);
        setId(session, sid);

        String canonicalDoc = "{\"version\":\"0.1\",\"root\":{\"type\":\"Text\",\"id\":\"title_txt\",\"variant\":\"title\",\"text\":\"Old\"}}";
        ChatMessage uiMsg = ChatMessage.createUiMessage(session, "Old", canonicalDoc, clock.instant(), UUID.randomUUID());
        setId(uiMsg, surfaceId);

        UiSurface surface = UiSurface.createInitial(surfaceId, sid, canonicalDoc, "{}", clock.instant());
        surface.applyRevision(2L - 1L, canonicalDoc, "{}", clock.instant());
        surface.applyRevision(2L, canonicalDoc, "{}", clock.instant());

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(uiMsg));
        when(surfaceRepo.findBySurfaceMessageIdAndSessionId(surfaceId, sid)).thenReturn(Optional.of(surface));
        when(patchLogRepo.findBySurfaceMessageIdAndClientRequestId(surfaceId, "stale-1")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.editUi(
                sid,
                surfaceId,
                new EditUiSurfaceRequest("Đổi tiêu đề", 0L, "title_txt", null),
                "stale-1",
                new A2uiLogScope()
        )).isInstanceOf(SurfaceRevisionConflictException.class)
                .satisfies(ex -> assertThat(((SurfaceRevisionConflictException) ex).getCurrentRevision()).isEqualTo(2L));
        verify(llmClient, never()).generateWithPrompts(any(), any());

        // Idempotency replay returns stored envelope without calling LLM
        UiPatchLog existingLog = UiPatchLog.create(
                surfaceId,
                sid,
                1L,
                2L,
                UiPatchOrigin.EDIT_PROMPT,
                null,
                "[{\"op\":\"updateProps\",\"id\":\"title_txt\",\"props\":{\"x\":\"New\"}}]",
                "replay-1",
                UUID.randomUUID(),
                clock.instant()
        );
        when(patchLogRepo.findBySurfaceMessageIdAndClientRequestId(surfaceId, "replay-1"))
                .thenReturn(Optional.of(existingLog));

        UiPatchEnvelopeResponse replayed = service.editUi(
                sid,
                surfaceId,
                new EditUiSurfaceRequest("Đổi tiêu đề", 1L, "title_txt", null),
                "replay-1",
                new A2uiLogScope()
        );
        assertThat(replayed.fromRevision()).isEqualTo(1L);
        assertThat(replayed.toRevision()).isEqualTo(2L);
        assertThat(replayed.uiPatch()).hasSize(1);
        verify(llmClient, never()).generateWithPrompts(any(), any());
    }

    @Test
    void editUiRetriesOnceOnInvalidLlmPatchThenFailsCleanlyWith502() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID surfaceId = UUID.randomUUID();
        ChatSession session = ChatSession.open("Repair Demo", null);
        setId(session, sid);

        String canonicalDoc = "{\"version\":\"0.1\",\"root\":{\"type\":\"Text\",\"id\":\"title_txt\",\"variant\":\"title\",\"text\":\"Old\"}}";
        ChatMessage uiMsg = ChatMessage.createUiMessage(session, "Old", canonicalDoc, clock.instant(), UUID.randomUUID());
        setId(uiMsg, surfaceId);
        UiSurface surface = UiSurface.createInitial(surfaceId, sid, canonicalDoc, "{}", clock.instant());

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(uiMsg));
        when(surfaceRepo.findBySurfaceMessageIdAndSessionId(surfaceId, sid)).thenReturn(Optional.of(surface));
        when(patchLogRepo.findBySurfaceMessageIdAndClientRequestId(surfaceId, "bad-llm")).thenReturn(Optional.empty());
        when(messageRepo.findOnceLockKeysBySurface(sid, surfaceId)).thenReturn(List.of());
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        when(llmClient.isConfigured()).thenReturn(true);
        when(llmClient.generateWithPrompts(any(), any()))
                .thenReturn(mapper.readTree("{\"uiPatch\":[{\"op\":\"updateProps\",\"id\":\"missing_id\",\"props\":{\"x\":\"A\"}}]}"))
                .thenReturn(mapper.readTree("{\"uiPatch\":[{\"op\":\"bogusOp\"}]}"));

        A2uiLogScope scope = new A2uiLogScope();
        assertThatThrownBy(() -> service.editUi(
                sid,
                surfaceId,
                new EditUiSurfaceRequest("Sửa tiêu đề", 0L, null, null),
                "bad-llm",
                scope
        )).isInstanceOf(LlmException.class)
                .satisfies(ex -> assertThat(((LlmException) ex).getErrorCode()).isEqualTo(ErrorCode.INVALID_OUTPUT));

        assertThat(scope.getRetryCount()).isEqualTo(1);
        assertThat(surface.getRevision()).isZero();
        verify(surfaceRepo, never()).saveAndFlush(any());
    }

    private static void setId(Object entity, UUID id) throws Exception {
        Field f = entity.getClass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }
}
