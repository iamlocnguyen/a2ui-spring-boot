package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.LlmProviderInfo;
import com.a2ui.springboot.service.LlmClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/a2ui")
@Tag(name = "A2UI LLMs", description = "Inspect configured LLM providers without exposing credentials")
public class LlmProviderController {

    private final LlmClient llmClient;

    public LlmProviderController(LlmClient llmClient) {
        this.llmClient = llmClient;
    }

    @GetMapping("/llms")
    @Operation(summary = "List configured LLM provider metadata (API keys redacted)")
    public List<LlmProviderInfo> listProviders() {
        return llmClient.availableProviders();
    }
}
