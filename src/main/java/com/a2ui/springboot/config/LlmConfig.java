package com.a2ui.springboot.config;

import com.a2ui.springboot.dto.LlmProviderType;
import com.a2ui.springboot.service.A2uiPromptBuilder;
import com.a2ui.springboot.service.AnthropicLlmClient;
import com.a2ui.springboot.service.LlmClient;
import com.a2ui.springboot.service.LlmClientConfig;
import com.a2ui.springboot.service.MultiLlmClient;
import com.a2ui.springboot.service.MultiLlmClient.ProviderSlot;
import com.a2ui.springboot.service.OpenAiCompatibleLlmClient;
import com.a2ui.springboot.service.PromptMode;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LlmConfig.LlmProperties.class)
public class LlmConfig {

    public record LlmProviderProperties(
            String id,
            String label,
            LlmProviderType providerType,
            String baseUrl,
            String apiKey,
            String model,
            Boolean supportsJsonMode,
            Integer timeoutSeconds,
            Integer maxTokens,
            PromptMode promptMode,
            Boolean tunedModelAck,
            Boolean enabled
    ) {
        @Override
        public String toString() {
            return "LlmProviderProperties[id=" + id
                    + ", providerType=" + providerType
                    + ", baseUrl=" + baseUrl
                    + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "***")
                    + ", model=" + model + "]";
        }
    }

    @ConfigurationProperties(prefix = "a2ui.llm")
    public record LlmProperties(
            String baseUrl,
            String apiKey,
            String model,
            Integer timeoutSeconds,
            Integer maxTokens,
            PromptMode promptMode,
            Boolean tunedModelAck,
            Boolean fallbackEnabled,
            List<LlmProviderProperties> providers
    ) {
        @ConstructorBinding
        public LlmProperties {
        }

        public LlmProperties(
                String baseUrl,
                String apiKey,
                String model,
                Integer timeoutSeconds,
                Integer maxTokens,
                PromptMode promptMode,
                Boolean tunedModelAck
        ) {
            this(baseUrl, apiKey, model, timeoutSeconds, maxTokens, promptMode, tunedModelAck, true, List.of());
        }

        @Override
        public String toString() {
            return "LlmProperties[baseUrl=" + baseUrl
                    + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "***")
                    + ", model=" + model
                    + ", timeoutSeconds=" + timeoutSeconds
                    + ", maxTokens=" + maxTokens
                    + ", promptMode=" + PromptMode.orDefault(promptMode)
                    + ", tunedModelAck=" + Boolean.TRUE.equals(tunedModelAck)
                    + ", fallbackEnabled=" + (fallbackEnabled == null || fallbackEnabled)
                    + ", providersCount=" + (providers == null ? 0 : providers.size()) + "]";
        }
    }

    @Bean
    public LlmClientConfig llmClientConfig(LlmProperties props) {
        PromptMode mode = PromptMode.orDefault(props.promptMode());
        boolean ack = Boolean.TRUE.equals(props.tunedModelAck());
        if (mode == PromptMode.MINIMAL && !ack) {
            throw new IllegalStateException(
                    "a2ui.llm.prompt-mode=MINIMAL requires a2ui.llm.tuned-model-ack=true "
                            + "(confirming A2UI_LLM_MODEL points to a fine-tuned model matching A2uiCatalog)."
            );
        }
        return new LlmClientConfig(
                "default",
                props.model(),
                LlmProviderType.OPENAI_COMPATIBLE,
                props.baseUrl(),
                props.apiKey(),
                props.model(),
                true,
                props.timeoutSeconds() != null ? props.timeoutSeconds() : 45,
                props.maxTokens() != null ? props.maxTokens() : 1500,
                mode,
                true
        );
    }

    @Bean
    public LlmClient llmClient(
            LlmProperties props,
            LlmClientConfig primaryConfig,
            ObjectMapper objectMapper,
            A2uiPromptBuilder promptBuilder
    ) {
        List<ProviderSlot> slots = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();

        if (primaryConfig.isConfigured()) {
            seenIds.add(primaryConfig.id());
            slots.add(new ProviderSlot(primaryConfig, instantiateClient(primaryConfig, objectMapper, promptBuilder)));
        }

        if (props.providers() != null) {
            for (LlmProviderProperties entry : props.providers()) {
                LlmClientConfig cfg = toProviderConfig(entry, props);
                if (!seenIds.add(cfg.id())) {
                    throw new IllegalStateException("Duplicate LLM provider id: " + cfg.id());
                }
                slots.add(new ProviderSlot(cfg, instantiateClient(cfg, objectMapper, promptBuilder)));
            }
        }

        if (slots.isEmpty()) {
            slots.add(new ProviderSlot(primaryConfig, instantiateClient(primaryConfig, objectMapper, promptBuilder)));
        }

        boolean fallback = props.fallbackEnabled() == null || props.fallbackEnabled();
        return new MultiLlmClient(slots, fallback);
    }

    private static LlmClientConfig toProviderConfig(LlmProviderProperties entry, LlmProperties defaults) {
        PromptMode mode = entry.promptMode() != null ? entry.promptMode() : PromptMode.orDefault(defaults.promptMode());
        boolean ack = Boolean.TRUE.equals(entry.tunedModelAck());
        if (mode == PromptMode.MINIMAL && !ack) {
            throw new IllegalStateException(
                    "LLM provider '" + entry.id() + "' with MINIMAL promptMode requires tunedModelAck=true"
            );
        }
        return new LlmClientConfig(
                entry.id(),
                entry.label(),
                entry.providerType() != null ? entry.providerType() : LlmProviderType.OPENAI_COMPATIBLE,
                entry.baseUrl(),
                entry.apiKey(),
                entry.model(),
                entry.supportsJsonMode() == null || entry.supportsJsonMode(),
                entry.timeoutSeconds() != null
                        ? entry.timeoutSeconds()
                        : (defaults.timeoutSeconds() != null ? defaults.timeoutSeconds() : 45),
                entry.maxTokens() != null
                        ? entry.maxTokens()
                        : (defaults.maxTokens() != null ? defaults.maxTokens() : 1500),
                mode,
                entry.enabled() == null || entry.enabled()
        );
    }

    private static LlmClient instantiateClient(
            LlmClientConfig cfg,
            ObjectMapper objectMapper,
            A2uiPromptBuilder promptBuilder
    ) {
        if (cfg.providerType() == LlmProviderType.ANTHROPIC) {
            return new AnthropicLlmClient(cfg, objectMapper, promptBuilder);
        }
        return new OpenAiCompatibleLlmClient(cfg, objectMapper, promptBuilder);
    }
}
