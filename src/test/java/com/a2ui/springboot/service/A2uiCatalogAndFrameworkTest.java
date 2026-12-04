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
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class A2uiCatalogAndFrameworkTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T08:00:00Z"), ZoneOffset.UTC);

    @Test
    void catalogIncludes11CoreComponentsAndSupportsCustomProviderInPromptAndValidator() {
        A2uiComponentProvider customProvider = () -> List.of(
                new A2uiComponentSpec(
                        "Rating",
                        "Star rating display",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(A2uiPropSpec.integer("stars", 1, 5, 5)),
                        null
                )
        );

        A2uiCatalog catalog = new A2uiCatalog(List.of(customProvider));
        assertThat(catalog.all()).hasSize(12);

        A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(catalog);
        String prompt = promptBuilder.buildSystemPrompt();
        assertThat(prompt).contains("Switch", "Select", "Badge", "Spacer", "Rating");

        A2uiValidator validator = new A2uiValidator(catalog, mapper);
        JsonNode doc = mapper.readTree("""
                {
                  "version": "0.1",
                  "root": {
                    "type": "Column",
                    "children": [
                      { "type": "Badge", "label": "Mới", "tone": "success" },
                      { "type": "Spacer", "size": "sm" },
                      { "type": "Switch", "id": "notify", "label": "Nhận thông báo", "value": true },
                      { "type": "Select", "id": "role", "options": ["User", "Admin"], "value": "User" },
                      { "type": "Rating", "stars": 4 },
                      { "type": "Button", "id": "apply_btn", "label": "Lọc", "action": "apply_filter", "once": false }
                    ]
                  }
                }
                """);

        String canonical = validator.validateAndCanonicalize(doc);
        JsonNode parsed = mapper.readTree(canonical);
        assertThat(parsed.path("root").path("children").get(4).path("stars").asInt()).isEqualTo(4);
    }

    @Test
    void rejectsCoreOverrideAndInvalidNewPrimitiveProps() {
        A2uiComponentProvider overrideProvider = () -> List.of(
                new A2uiComponentSpec(
                        "Button",
                        "Override attempt",
                        true,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        true,
                        Map.of(),
                        null
                )
        );
        assertThatThrownBy(() -> new A2uiCatalog(List.of(overrideProvider)))
                .isInstanceOf(IllegalStateException.class);

        A2uiValidator validator = new A2uiValidator(mapper);
        assertInvalid(validator, """
                {"version":"0.1","root":{"type":"Switch","id":"sw","label":"On","value":"true"}}
                """);
        assertInvalid(validator, """
                {"version":"0.1","root":{"type":"Select","id":"sel","options":["A","A"]}}
                """);
        assertInvalid(validator, """
                {"version":"0.1","root":{"type":"Select","id":"sel","options":["A","B"],"value":"C"}}
                """);
        assertInvalid(validator, """
                {"version":"0.1","root":{"type":"Badge","label":"OK","tone":"purple"}}
                """);
        assertInvalid(validator, """
                {"version":"0.1","root":{"type":"Spacer","size":"huge"}}
                """);
    }

    @Test
    void supportsTypedValuesRepeatableButtonsAndOnceLockingInActionService() throws Exception {
        ChatSessionRepository sessionRepo = mock(ChatSessionRepository.class);
        ChatMessageRepository messageRepo = mock(ChatMessageRepository.class);
        UiActionService actionService = new UiActionService(
                sessionRepo,
                messageRepo,
                new A2uiValidator(mapper),
                mapper,
                clock
        );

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
                      { "type": "Switch", "id": "notify", "label": "Notify", "value": false },
                      { "type": "Select", "id": "tier", "options": ["Free", "Pro"], "value": "Free" },
                      { "type": "Button", "id": "filter_btn", "label": "Apply", "action": "apply_filter", "once": false },
                      { "type": "Button", "id": "submit_btn", "label": "Submit", "action": "submit_final", "once": true }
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
        when(messageRepo.findBySession_IdAndClientRequestId(any(), any())).thenReturn(Optional.empty());
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(surfaceMsg));
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        // Repeatable button (once=false) succeeds multiple times with typed values
        ChatMessageResponse r1 = actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("filter_btn", Map.of("notify", true, "tier", "Pro")),
                "k1"
        );
        ChatMessageResponse r2 = actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("filter_btn", Map.of("notify", false, "tier", "Free")),
                "k2"
        );
        assertThat(r1.kind()).isEqualTo(ChatMessageKind.ACTION);
        assertThat(r2.kind()).isEqualTo(ChatMessageKind.ACTION);

        // Wrong type for Switch ("true" string) -> 400
        assertThatThrownBy(() -> actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("filter_btn", Map.of("notify", "true")),
                "k3"
        )).isInstanceOf(InvalidUiActionException.class);

        // Invalid option for Select -> 400
        assertThatThrownBy(() -> actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("filter_btn", Map.of("tier", "Enterprise")),
                "k4"
        )).isInstanceOf(InvalidUiActionException.class);

        // once=true button succeeds once, then throws 409 ALREADY_SUBMITTED
        when(messageRepo.existsBySession_IdAndOnceLockKey(sid, surfaceId + ":submit_btn"))
                .thenReturn(false)
                .thenReturn(true);

        ChatMessageResponse onceOk = actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("submit_btn", Map.of("notify", true)),
                "k5"
        );
        assertThat(onceOk.kind()).isEqualTo(ChatMessageKind.ACTION);

        assertThatThrownBy(() -> actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("submit_btn", Map.of("notify", true)),
                "k6"
        )).isInstanceOf(UiActionAlreadySubmittedException.class);
    }

    @Test
    void rejectsCollidingAliasesAtStartupAndSupportsActionsOnCompactSurfaces() throws Exception {
        // Duplicate component alias -> fail startup
        A2uiComponentProvider dupAlias = () -> List.of(
                new A2uiComponentSpec("ProductCard", "card", "Product", false, ChildPolicy.NONE, 0, InputKind.NONE, false, Map.of(), null)
        );
        assertThatThrownBy(() -> new A2uiCatalog(List.of(dupAlias)))
                .isInstanceOf(IllegalStateException.class);

        // Component name colliding case-insensitively with core alias 'col' -> fail startup
        A2uiComponentProvider nameHitsAlias = () -> List.of(
                new A2uiComponentSpec("Col", "Custom", false, ChildPolicy.NONE, 0, InputKind.NONE, false, Map.of(), null)
        );
        assertThatThrownBy(() -> new A2uiCatalog(List.of(nameHitsAlias)))
                .isInstanceOf(IllegalStateException.class);

        // Duplicate prop alias on same component -> fail startup
        A2uiComponentProvider dupPropAlias = () -> List.of(
                new A2uiComponentSpec(
                        "Widget",
                        "wdg",
                        "Widget",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.string("title", true, true, false, 40).withAlias("lbl"),
                                A2uiPropSpec.string("subtitle", false, false, false, 40).withAlias("lbl")
                        ),
                        null
                )
        );
        assertThatThrownBy(() -> new A2uiCatalog(List.of(dupPropAlias)))
                .isInstanceOf(IllegalStateException.class);

        // Reserved alias / prop name rejected
        assertThatThrownBy(() -> A2uiPropSpec.string("toString", false, false, false, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> A2uiPropSpec.string("title", false, false, false, 10).withAlias("c"))
                .isInstanceOf(IllegalArgumentException.class);

        // Action service against stored compact v:1 payload
        ChatSessionRepository sessionRepo = mock(ChatSessionRepository.class);
        ChatMessageRepository messageRepo = mock(ChatMessageRepository.class);
        UiActionService actionService = new UiActionService(
                sessionRepo,
                messageRepo,
                new A2uiValidator(mapper),
                mapper,
                clock
        );

        UUID sid = UUID.randomUUID();
        UUID surfaceId = UUID.randomUUID();
        ChatSession session = ChatSession.open("Compact test", null);
        setId(session, sid);

        String compactPayload = """
                {"v":1,"r":{"t":"col","c":[
                  {"t":"sw","id":"notify","l":"Notify"},
                  {"t":"sel","id":"tier","opt":["Free","Pro"],"val":"Free"},
                  {"t":"btn","id":"go_btn","l":"Go","act":"go_now","onc":true}
                ]}}
                """;
        ChatMessage compactSurface = ChatMessage.createUiMessage(
                session,
                "Compact",
                compactPayload,
                clock.instant(),
                UUID.randomUUID()
        );
        setId(compactSurface, surfaceId);

        when(sessionRepo.findById(sid)).thenReturn(Optional.of(session));
        when(messageRepo.findBySession_IdAndClientRequestId(any(), any())).thenReturn(Optional.empty());
        when(messageRepo.findById(surfaceId)).thenReturn(Optional.of(compactSurface));
        when(messageRepo.saveAndFlush(any(ChatMessage.class))).thenAnswer(inv -> {
            ChatMessage m = inv.getArgument(0);
            setId(m, UUID.randomUUID());
            return m;
        });

        ChatMessageResponse actionRes = actionService.submitAction(
                sid,
                surfaceId,
                new SubmitUiActionRequest("go_btn", Map.of("notify", true, "tier", "Pro")),
                "compact-act-1"
        );
        assertThat(actionRes.kind()).isEqualTo(ChatMessageKind.ACTION);
        assertThat(actionRes.content()).contains("go_now");
    }

    private void assertInvalid(A2uiValidator validator, String json) {
        JsonNode node = mapper.readTree(json);
        assertThatThrownBy(() -> validator.validateAndCanonicalize(node))
                .isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_OUTPUT);
    }

    private static void setId(Object entity, UUID id) throws Exception {
        Field f = entity.getClass().getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
    }
}
