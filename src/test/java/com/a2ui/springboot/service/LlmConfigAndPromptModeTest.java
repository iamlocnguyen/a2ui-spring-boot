package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.config.LlmConfig;
import com.a2ui.springboot.config.LlmConfig.LlmProperties;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class LlmConfigAndPromptModeTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final LlmConfig llmConfig = new LlmConfig();

    @Test
    void defaultsToCompactAndRequiresAckForMinimalMode() {
        LlmClientConfig defaultCfg = llmConfig.llmClientConfig(new LlmProperties(
                "https://example.test/v1",
                "test-key",
                "gemini-2.5-flash",
                null,
                null,
                null,
                null
        ));
        assertThat(defaultCfg.promptMode()).isEqualTo(PromptMode.COMPACT);

        assertThatThrownBy(() -> llmConfig.llmClientConfig(new LlmProperties(
                "https://example.test/v1",
                "test-key",
                "tuned-gemini",
                45,
                1500,
                PromptMode.MINIMAL,
                false
        ))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tuned-model-ack=true");

        assertThatThrownBy(() -> llmConfig.llmClientConfig(new LlmProperties(
                "https://example.test/v1",
                "test-key",
                "tuned-gemini",
                45,
                1500,
                PromptMode.MINIMAL,
                null
        ))).isInstanceOf(IllegalStateException.class);

        LlmClientConfig minimalCfg = llmConfig.llmClientConfig(new LlmProperties(
                "https://example.test/v1",
                "test-key",
                "tuned-gemini",
                45,
                1500,
                PromptMode.MINIMAL,
                true
        ));
        assertThat(minimalCfg.promptMode()).isEqualTo(PromptMode.MINIMAL);
    }

    @Test
    void minimalPromptEmitsOneLineForCoreAndAppendsOnlyCustomComponentsWithCap() {
        A2uiPromptBuilder coreBuilder = new A2uiPromptBuilder(new A2uiCatalog(List.of()));
        String minimalCore = coreBuilder.buildSystemPrompt(PromptMode.MINIMAL);
        assertThat(minimalCore).isEqualTo(A2uiPromptBuilder.MINIMAL_INSTRUCTION);
        assertThat(minimalCore.length()).isLessThan(100);

        String compactCore = coreBuilder.buildSystemPrompt(PromptMode.COMPACT);
        assertThat(compactCore).contains("col (Column", "btn (Button");
        assertThat(minimalCore.length()).isLessThan(compactCore.length() / 5);

        A2uiComponentProvider customProvider = () -> List.of(
                new A2uiComponentSpec(
                        "Rating",
                        "rt",
                        "Star rating",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(A2uiPropSpec.integer("stars", 1, 5, 5).withAlias("st")),
                        null
                )
        );
        A2uiPromptBuilder customBuilder = new A2uiPromptBuilder(new A2uiCatalog(List.of(customProvider)));
        String minimalCustom = customBuilder.buildSystemPrompt(PromptMode.MINIMAL);
        assertThat(minimalCustom)
                .startsWith(A2uiPromptBuilder.MINIMAL_INSTRUCTION)
                .contains("Extra components:")
                .contains("\"t\":\"rt\"")
                .doesNotContain("\"t\":\"col\"");

        // Oversized custom provider block (> 2000 chars) fails fast in MINIMAL mode
        List<A2uiComponentSpec> manyCustom = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            manyCustom.add(new A2uiComponentSpec(
                    "CustomWidget" + i,
                    "cw" + i,
                    "Custom widget description number " + i + " with extra padding",
                    false,
                    ChildPolicy.NONE,
                    0,
                    InputKind.NONE,
                    false,
                    A2uiComponentSpec.propMap(A2uiPropSpec.string("title", true, true, false, 80).withAlias("ttl")),
                    null
            ));
        }
        A2uiPromptBuilder oversizedBuilder = new A2uiPromptBuilder(new A2uiCatalog(List.of(() -> manyCustom)));
        assertThatThrownBy(() -> oversizedBuilder.buildSystemPrompt(PromptMode.MINIMAL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds");
    }

    @Test
    void llmClientSendsMinimalSystemAndRepairPromptsOverHttp() throws Exception {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            String reply = """
                    {"choices":[{"message":{"content":"{\\"v\\":1,\\"r\\":{\\"t\\":\\"hr\\"}}"}}]}
                    """;
            byte[] respBytes = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, respBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(respBytes);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LlmClientConfig cfg = new LlmClientConfig(
                    "http://127.0.0.1:" + port + "/v1",
                    "test-key",
                    "tuned-gemini",
                    10,
                    500,
                    PromptMode.MINIMAL
            );
            A2uiPromptBuilder builder = new A2uiPromptBuilder(new A2uiCatalog(List.of()));
            OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(cfg, mapper, builder);

            String longErr = "line1\nline2 " + "x".repeat(400);
            JsonNode res = client.generateA2ui(List.of("USER (TEXT): hello"), "Tạo divider", longErr);
            assertThat(res.path("v").asInt()).isEqualTo(1);

            JsonNode reqJson = mapper.readTree(capturedBody.get());
            assertThat(reqJson.path("messages").get(0).path("content").asString())
                    .isEqualTo(A2uiPromptBuilder.MINIMAL_INSTRUCTION);
            String userContent = reqJson.path("messages").get(1).path("content").asString();
            assertThat(userContent)
                    .contains("Recent session context:\n- USER (TEXT): hello")
                    .contains("User UI request:\nTạo divider")
                    .contains("Invalid: line1 line2 ")
                    .contains("Return ONLY corrected minified A2UI v:1 JSON.");
            assertThat(userContent.length()).isLessThan(450);
        } finally {
            server.stop(0);
        }
    }
}
