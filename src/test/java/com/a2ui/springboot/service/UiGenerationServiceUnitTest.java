package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.a2ui.springboot.dto.GenerateUiResponse;
import com.a2ui.springboot.entity.ChatMessage;
import com.a2ui.springboot.entity.ChatMessageKind;
import com.a2ui.springboot.entity.ChatMessageSender;
import com.a2ui.springboot.entity.ChatSession;
import com.a2ui.springboot.entity.ChatSessionAlreadyClosedException;
import com.a2ui.springboot.repository.ChatMessageRepository;
import com.a2ui.springboot.repository.ChatSessionRepository;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class UiGenerationServiceUnitTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T08:00:00Z"), ZoneOffset.UTC);

    private ChatSessionRepository sessionRepo;
    private ChatMessageRepository messageRepo;
    private TransactionTemplate txTemplate;
    private LlmClient llmClient;
    private UiGenerationService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        sessionRepo = mock(ChatSessionRepository.class);
        messageRepo = mock(ChatMessageRepository.class);
        txTemplate = mock(TransactionTemplate.class);
        llmClient = mock(LlmClient.class);

        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(mock(TransactionStatus.class));
        });

        service = new UiGenerationService(
                sessionRepo,
                messageRepo,
                txTemplate,
                llmClient,
                new A2uiValidator(mapper),
                mapper,
                clock
        );
    }

    @Test
    void generatesAndPersistsUserAndAssistantUiPair() throws Exception {
        UUID sid = UUID.randomUUID();
        ChatSession session = openSession(sid);
        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(sid, "req-1")).thenReturn(Optional.empty());
        when(messageRepo.findTop10BySession_IdOrderByCreatedAtDescIdDesc(sid)).thenReturn(List.of());
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        when(llmClient.isConfigured()).thenReturn(true);
        JsonNode validUi = mapper.readTree("""
                {"version":"0.1","root":{"type":"Text","variant":"title","text":"Xin chào A2UI"}}
                """);
        when(llmClient.generateA2ui(anyList(), eq("Tạo tiêu đề"), isNull())).thenReturn(validUi);

        GenerateUiResponse res = service.generate(sid, "Tạo tiêu đề", "req-1");
        assertThat(res.userMessage().sender()).isEqualTo(ChatMessageSender.USER);
        assertThat(res.assistantMessage().sender()).isEqualTo(ChatMessageSender.ASSISTANT);
        assertThat(res.assistantMessage().kind()).isEqualTo(ChatMessageKind.UI);
        assertThat(res.assistantMessage().content()).isEqualTo("Xin chào A2UI");
        assertThat(res.assistantMessage().uiPayload().path("r").path("id").asString()).isEqualTo("root");
    }

    @Test
    void retriesOnceOnInvalidLlmOutputAndSucceeds() throws Exception {
        UUID sid = UUID.randomUUID();
        ChatSession session = openSession(sid);
        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(sid, "req-2")).thenReturn(Optional.empty());
        when(messageRepo.findTop10BySession_IdOrderByCreatedAtDescIdDesc(sid)).thenReturn(List.of());
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        when(llmClient.isConfigured()).thenReturn(true);
        JsonNode badUi = mapper.readTree("{\"version\":\"0.1\",\"root\":{\"type\":\"Image\"}}");
        JsonNode goodUi = mapper.readTree("{\"version\":\"0.1\",\"root\":{\"type\":\"Divider\"}}");
        when(llmClient.generateA2ui(anyList(), eq("Tạo divider"), isNull())).thenReturn(badUi);
        when(llmClient.generateA2ui(anyList(), eq("Tạo divider"), any(String.class))).thenReturn(goodUi);

        GenerateUiResponse res = service.generate(sid, "Tạo divider", "req-2");
        assertThat(res.assistantMessage().kind()).isEqualTo(ChatMessageKind.UI);
        verify(llmClient, times(2)).generateA2ui(anyList(), eq("Tạo divider"), any());
    }

    @Test
    void failsCleanlyWhenNotConfiguredOrSessionClosedBetweenPhases() throws Exception {
        UUID sid = UUID.randomUUID();
        ChatSession session = openSession(sid);
        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(sid, "req-3")).thenReturn(Optional.empty());
        when(messageRepo.findTop10BySession_IdOrderByCreatedAtDescIdDesc(sid)).thenReturn(List.of());
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        when(llmClient.isConfigured()).thenReturn(false);
        assertThatThrownBy(() -> service.generate(sid, "Tạo form", "req-3"))
                .isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).getErrorCode())
                .isEqualTo(ErrorCode.NOT_CONFIGURED);

        // Session closed in TX2 after LLM returns
        when(llmClient.isConfigured()).thenReturn(true);
        when(llmClient.generateA2ui(anyList(), eq("Tạo form"), isNull()))
                .thenAnswer(inv -> {
                    session.close(clock.instant());
                    return mapper.readTree("{\"version\":\"0.1\",\"root\":{\"type\":\"Divider\"}}");
                });
        assertThatThrownBy(() -> service.generate(sid, "Tạo form", "req-3"))
                .isInstanceOf(ChatSessionAlreadyClosedException.class);
    }

    @Test
    void replaysCachedPairWithoutCallingLlm() throws Exception {
        UUID sid = UUID.randomUUID();
        ChatSession session = openSession(sid);
        ChatMessage userMsg = ChatMessage.createUserMessage(session, "Tạo form", clock.instant(), "req-replay");
        setId(userMsg, UUID.randomUUID());
        ChatMessage uiMsg = ChatMessage.createUiMessage(
                session,
                "Form",
                "{\"version\":\"0.1\",\"root\":{\"type\":\"Divider\"}}",
                clock.instant(),
                userMsg.getId()
        );
        setId(uiMsg, UUID.randomUUID());

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(sid, "req-replay"))
                .thenReturn(Optional.of(userMsg));
        when(messageRepo.findFirstBySession_IdAndSourceMessageIdAndSender(
                sid,
                userMsg.getId(),
                ChatMessageSender.ASSISTANT
        )).thenReturn(Optional.of(uiMsg));

        GenerateUiResponse res = service.generate(sid, "Tạo form", "req-replay");
        assertThat(res.assistantMessage().id()).isEqualTo(uiMsg.getId());
        verify(llmClient, never()).generateA2ui(anyList(), any(), any());
    }

    @Test
    void persistsCompactPayloadCompactsLegacyHistoryContextAndPromptUsesCompactSchema() throws Exception {
        UUID sid = UUID.randomUUID();
        ChatSession session = openSession(sid);
        ChatMessage legacyUi = ChatMessage.createUiMessage(
                session,
                "Cũ",
                "{\"version\":\"0.1\",\"root\":{\"type\":\"Text\",\"variant\":\"title\",\"text\":\"Cũ\"}}",
                clock.instant(),
                UUID.randomUUID()
        );
        setId(legacyUi, UUID.randomUUID());
        ChatMessage brokenUi = ChatMessage.createUiMessage(
                session,
                "Fallback",
                "{\"version\":\"0.1\",\"root\":{\"type\":\"Unknown\"}}",
                clock.instant(),
                UUID.randomUUID()
        );
        setId(brokenUi, UUID.randomUUID());

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(sid, "req-compact")).thenReturn(Optional.empty());
        when(messageRepo.findTop10BySession_IdOrderByCreatedAtDescIdDesc(sid))
                .thenReturn(List.of(brokenUi, legacyUi));
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        when(llmClient.isConfigured()).thenReturn(true);
        JsonNode compactReply = mapper.readTree("""
                {"v":1,"r":{"t":"col","c":[{"t":"txt","vr":"t","x":"Mới"},{"t":"btn","id":"b1","l":"OK","act":"ok"}]}}
                """);
        when(llmClient.generateA2ui(anyList(), eq("Tạo mới"), isNull())).thenReturn(compactReply);

        GenerateUiResponse res = service.generate(sid, "Tạo mới", "req-compact");
        assertThat(res.assistantMessage().content()).isEqualTo("Mới");
        assertThat(res.assistantMessage().uiPayload().path("v").asInt()).isEqualTo(1);
        assertThat(res.assistantMessage().uiPayload().path("r").path("t").asString()).isEqualTo("col");

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<String>> ctxCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(llmClient).generateA2ui(ctxCaptor.capture(), eq("Tạo mới"), isNull());
        List<String> sentContext = ctxCaptor.getValue();
        assertThat(sentContext.get(0)).contains("\"v\":1").doesNotContain("\"version\"");
        assertThat(sentContext.get(1)).endsWith("Fallback");

        String sysPrompt = new A2uiPromptBuilder(new A2uiCatalog(List.of())).buildSystemPrompt();
        assertThat(sysPrompt).contains("{\"v\":1,\"r\":<Component>}", "\"t\":\"col\"", "\"t\":\"btn\"");
    }

    private ChatSession openSession(UUID id) throws Exception {
        ChatSession s = ChatSession.open("Test", null);
        setId(s, id);
        return s;
    }

    private static void setId(Object entity, UUID id) throws Exception {
        Field f = entity.getClass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }
}
