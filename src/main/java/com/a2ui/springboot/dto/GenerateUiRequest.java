package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.ChatConstraints;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "Request payload to generate an A2UI surface via LLM")
public record GenerateUiRequest(
        @Schema(description = "UI generation prompt", example = "Tạo form đăng nhập gồm email và mật khẩu")
        @NotBlank(message = "prompt must not be blank")
        @Size(max = ChatConstraints.MAX_CONTENT_LENGTH, message = "prompt must be at most 2000 characters")
        @Pattern(regexp = "^[^\\u0000]*$", message = "prompt must not contain null characters")
        String prompt,

        @Schema(description = "Optional configured LLM provider id (e.g. 'default', 'openai', 'claude', 'ollama')", example = "default")
        @Size(max = 64, message = "llmId must be at most 64 characters")
        @Pattern(regexp = "^[A-Za-z0-9._-]*$", message = "llmId contains invalid characters")
        String llmId
) {
    public GenerateUiRequest(String prompt) {
        this(prompt, null);
    }
}
