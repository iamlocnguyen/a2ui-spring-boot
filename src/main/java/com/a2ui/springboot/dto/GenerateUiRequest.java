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
        String prompt
) {
}
