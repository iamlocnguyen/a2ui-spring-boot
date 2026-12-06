package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.ChatConstraints;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "Request payload to open a new chat session")
public record CreateChatSessionRequest(
        @Schema(description = "Optional session title; defaults to 'Phiên chat mới' when omitted", example = "Phiên hỏi đáp A2UI")
        @Size(max = ChatConstraints.MAX_TITLE_LENGTH, message = "title must be at most 120 characters")
        @Pattern(
                regexp = "^(?!\\s*$)[^\\p{Cntrl}]+$",
                message = "title must not be blank or contain control characters"
        )
        String title,

        @Schema(description = "Optional user database key (defaults to 'dev')", example = "retail")
        @Pattern(
                regexp = "^[a-z][a-z0-9_]{1,31}$",
                message = "dbKey must be 2-32 lowercase alphanumeric/underscore characters starting with a letter"
        )
        String dbKey
) {
    public CreateChatSessionRequest(String title) {
        this(title, null);
    }
}
