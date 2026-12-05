package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.dto.LlmProviderInfo;
import com.a2ui.springboot.dto.LlmProviderType;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import com.a2ui.springboot.service.MultiLlmClient.ProviderSlot;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class MultiLlmClientTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiPromptBuilder promptBuilder = new A2uiPromptBuilder(new A2uiCatalog(List.of()));

    @Test
    void routesAcrossOpenAiCompatibleAnthropicClaudeAndLocalOllamaWithFallback() throws Exception {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicReference<String> claudeHeaderKey = new AtomicReference<>();
        AtomicReference<String> claudeVersion = new AtomicReference<>();
        AtomicReference<String> ollamaAuth = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Primary OpenAI-compatible returns 503
        server.createContext("/primary/v1/chat/completions", ex -> {
            primaryCalls.incrementAndGet();
            ex.sendResponseHeaders(503, -1);
            ex.close();
        });
        // Secondary Anthropic Claude returns prose-wrapped JSON
        server.createContext("/anthropic/v1/messages", ex -> {
            claudeHeaderKey.set(ex.getRequestHeaders().getFirst("x-api-key"));
            claudeVersion.set(ex.getRequestHeaders().getFirst("anthropic-version"));
            String reply = """
                    {"content":[{"type":"text","text":"```json\\n{\\"v\\":1,\\"r\\":{\\"t\\":\\"hr\\"}}\\n```"}]}
                    """;
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        // Local Ollama endpoint with empty apiKey works on localhost
        server.createContext("/ollama/v1/chat/completions", ex -> {
            ollamaAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
            String reply = """
                    {"choices":[{"message":{"content":"Sure here is JSON: {\\"v\\":1,\\"r\\":{\\"t\\":\\"txt\\",\\"x\\":\\"Ollama OK\\"}}"}}]}
                    """;
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        try {
            int port = server.getAddress().getPort();
            LlmClientConfig openaiCfg = new LlmClientConfig(
                    "openai", "GPT-4o", LlmProviderType.OPENAI_COMPATIBLE,
                    "http://127.0.0.1:" + port + "/primary/v1", "sk-secret-openai-1234",
                    "gpt-4o-mini", true, 10, 500, PromptMode.COMPACT, true
            );
            LlmClientConfig claudeCfg = new LlmClientConfig(
                    "claude", "Claude Sonnet", LlmProviderType.ANTHROPIC,
                    "http://127.0.0.1:" + port + "/anthropic", "sk-ant-secret-5678",
                    "claude-sonnet-4-5", true, 10, 500, PromptMode.COMPACT, true
            );
            LlmClientConfig ollamaCfg = new LlmClientConfig(
                    "ollama", "Local Llama", LlmProviderType.OPENAI_COMPATIBLE,
                    "http://localhost:" + port + "/ollama/v1", "",
                    "llama3.2", false, 10, 500, PromptMode.COMPACT, true
            );

            assertThat(ollamaCfg.isConfigured()).isTrue();
            assertThat(openaiCfg.toString()).doesNotContain("sk-secret");

            MultiLlmClient router = new MultiLlmClient(List.of(
                    new ProviderSlot(openaiCfg, new OpenAiCompatibleLlmClient(openaiCfg, mapper, promptBuilder)),
                    new ProviderSlot(claudeCfg, new AnthropicLlmClient(claudeCfg, mapper, promptBuilder)),
                    new ProviderSlot(ollamaCfg, new OpenAiCompatibleLlmClient(ollamaCfg, mapper, promptBuilder))
            ), true);

            // Auto routing falls back from failing primary (503) to Claude
            JsonNode autoRes = router.generateWithPrompts("sys", "usr", Duration.ofSeconds(10), null);
            assertThat(primaryCalls.get()).isEqualTo(1);
            assertThat(autoRes.path("r").path("t").asString()).isEqualTo("hr");
            assertThat(claudeHeaderKey.get()).isEqualTo("sk-ant-secret-5678");
            assertThat(claudeVersion.get()).isEqualTo("2023-06-01");

            // Explicit llmId="ollama" routes straight to local Ollama without Authorization header
            JsonNode ollamaRes = router.generateWithPrompts("sys", "usr", Duration.ofSeconds(10), "ollama");
            assertThat(ollamaRes.path("r").path("x").asString()).isEqualTo("Ollama OK");
            assertThat(ollamaAuth.get()).isNull();

            // Unknown llmId throws NOT_CONFIGURED without silently falling back
            assertThatThrownBy(() -> router.generateWithPrompts("sys", "usr", Duration.ofSeconds(5), "unknown"))
                    .isInstanceOf(LlmException.class)
                    .extracting(e -> ((LlmException) e).getErrorCode())
                    .isEqualTo(ErrorCode.NOT_CONFIGURED);

            // Public provider info redacts keys and marks primary cleanly
            List<LlmProviderInfo> infos = router.availableProviders();
            assertThat(infos).hasSize(3);
            assertThat(infos.get(0).primary()).isTrue();
            assertThat(infos.get(1).providerType()).isEqualTo(LlmProviderType.ANTHROPIC);
        } finally {
            server.stop(0);
        }
    }
}
