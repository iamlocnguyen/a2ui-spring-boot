package com.a2ui.springboot.config;

import com.a2ui.springboot.service.A2uiPromptBuilder;
import com.a2ui.springboot.service.LlmClient;
import com.a2ui.springboot.service.LlmClientConfig;
import com.a2ui.springboot.service.OpenAiCompatibleLlmClient;
import com.a2ui.springboot.service.PromptMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LlmConfig.LlmProperties.class)
public class LlmConfig {

    @ConfigurationProperties(prefix = "a2ui.llm")
    public record LlmProperties(
            String baseUrl,
            String apiKey,
            String model,
            Integer timeoutSeconds,
            Integer maxTokens,
            PromptMode promptMode,
            Boolean tunedModelAck
    ) {
        @Override
        public String toString() {
            return "LlmProperties[baseUrl=" + baseUrl
                    + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "***")
                    + ", model=" + model
                    + ", timeoutSeconds=" + timeoutSeconds
                    + ", maxTokens=" + maxTokens
                    + ", promptMode=" + PromptMode.orDefault(promptMode)
                    + ", tunedModelAck=" + Boolean.TRUE.equals(tunedModelAck) + "]";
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
                props.baseUrl(),
                props.apiKey(),
                props.model(),
                props.timeoutSeconds() != null ? props.timeoutSeconds() : 45,
                props.maxTokens() != null ? props.maxTokens() : 1500,
                mode
        );
    }

    @Bean
    public LlmClient llmClient(LlmClientConfig config, ObjectMapper objectMapper, A2uiPromptBuilder promptBuilder) {
        return new OpenAiCompatibleLlmClient(config, objectMapper, promptBuilder);
    }
}
