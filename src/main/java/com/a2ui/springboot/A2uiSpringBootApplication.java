package com.a2ui.springboot;

import com.google.genai.Client;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class A2uiSpringBootApplication {

    public static void main(String[] args) {
        SpringApplication.run(A2uiSpringBootApplication.class, args);
    }

    /**
     * Supplies a placeholder {@link Client} only when {@code spring.ai.google.genai.api-key} is blank,
     * allowing the app to boot cleanly while {@code LlmClient.requireConfigured()} rejects chat calls
     * with {@code LLM_NOT_CONFIGURED}.
     *
     * @return placeholder Google GenAI client that is never invoked by {@code LlmClient}
     */
    @Bean
    @ConditionalOnExpression("'${spring.ai.google.genai.api-key:}'.isBlank()")
    Client unconfiguredGoogleGenAiClient() {
        return Client.builder().apiKey("not-configured").build();
    }
}
