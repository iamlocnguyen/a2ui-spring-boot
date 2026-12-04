package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.ChatConstraints;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "Request payload to send a message in a chat session")
public record SendChatMessageRequest(
        @Schema(description = "Plain-text message content", example = "Xin chào!")
        @NotBlank(message = "content must not be blank")
        @Size(max = ChatConstraints.MAX_CONTENT_LENGTH, message = "content must be at most 2000 characters")
        @Pattern(regexp = "^[^\\u0000]*$", message = "content must not contain null characters")
        String content
) {
}
