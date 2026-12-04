package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.a2ui.springboot.dto.ChatMessageResponse;
import com.a2ui.springboot.dto.SubmitUiActionRequest;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class UiActionServiceUnitTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T08:00:00Z"), ZoneOffset.UTC);

    private ChatSessionRepository sessionRepo;
    private ChatMessageRepository messageRepo;
    private UiActionService service;

    @BeforeEach
    void setUp() {
        sessionRepo = mock(ChatSessionRepository.class);
        messageRepo = mock(ChatMessageRepository.class);
        service = new UiActionService(sessionRepo, messageRepo, new A2uiValidator(mapper), mapper, clock);
    }

    @Test
    void recordsValidActionAndRejectsInvalidOrDuplicateSubmissions() throws Exception {
        UUID sid = UUID.randomUUID();
        UUID surfaceId = UUID.randomUUID();
        ChatSession session = ChatSession.open("Test", null);
        setId(session, sid);

        String uiPayload = """
                {
                  "version": "0.1",
                  "root": {
                    "type": "Column",
                    "children": [
                      { "type": "TextInput", "id": "email", "maxLength": 10 },
                      { "type": "Button", "id": "go_btn", "label": "Go", "action": "submit_email", "once": true }
                    ]
                  }
                }
                """;
        ChatMessage surfaceMsg = ChatMessage.createUiMessage(
                session,
                "Form",
                uiPayload,
                clock.instant(),
                UUID.randomUUID()
        );
        setId(surfaceMsg, surfaceId);

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(eqKey("act-1"), any())).thenReturn(Optional.empty());
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(surfaceMsg));
        when(messageRepo.existsBySession_IdAndOnceLockKey(sid, surfaceId + ":go_btn"))
                .thenReturn(false);
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        ChatMessageResponse ok = service.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("go_btn", Map.of("email", "a@b.c")),
                "act-1"
        );
        assertThat(ok.kind()).isEqualTo(ChatMessageKind.ACTION);
        assertThat(ok.sourceMessageId()).isEqualTo(surfaceId);

        // Unknown buttonId -> 400
        assertThatThrownBy(() -> service.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("missing_btn", Map.of()),
                "act-2"
        )).isInstanceOf(InvalidUiActionException.class);

        // Unknown input field -> 400
        assertThatThrownBy(() -> service.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("go_btn", Map.of("hacked_field", "1")),
                "act-3"
        )).isInstanceOf(InvalidUiActionException.class);

        // Value exceeding maxLength 10 -> 400
        assertThatThrownBy(() -> service.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("go_btn", Map.of("email", "12345678901")),
                "act-4"
        )).isInstanceOf(InvalidUiActionException.class);

        // Already submitted (once=true) -> 409
        when(messageRepo.existsBySession_IdAndOnceLockKey(sid, surfaceId + ":go_btn"))
                .thenReturn(true);
        assertThatThrownBy(() -> service.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("go_btn", Map.of()),
                "act-5"
        )).isInstanceOf(UiActionAlreadySubmittedException.class);
    }

    private static UUID eqKey(String ignored) {
        return org.mockito.ArgumentMatchers.any();
    }

    private static void setId(Object entity, UUID id) throws Exception {
        Field f = entity.getClass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }
}
