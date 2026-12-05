package com.a2ui.springboot.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.a2ui.springboot.dto.LlmProviderInfo;
import com.a2ui.springboot.dto.LlmProviderType;
import com.a2ui.springboot.service.LlmClient;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = LlmProviderController.class)
class LlmProviderControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private LlmClient llmClient;

    @Test
    void listsConfiguredLlmProvidersWithoutSecrets() throws Exception {
        when(llmClient.availableProviders()).thenReturn(List.of(
                new LlmProviderInfo("default", "Gemini Flash", LlmProviderType.OPENAI_COMPATIBLE, "gemini-3.5-flash-lite", true, true),
                new LlmProviderInfo("claude", "Claude Sonnet", LlmProviderType.ANTHROPIC, "claude-sonnet-4-5", true, false)
        ));

        mockMvc.perform(get("/api/a2ui/llms"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value("default"))
                .andExpect(jsonPath("$[1].providerType").value("ANTHROPIC"))
                .andExpect(content().string(not(containsString("apiKey"))));
    }
}
