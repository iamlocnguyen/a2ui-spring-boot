package com.a2ui.springboot.dto;

import com.a2ui.springboot.entity.ChatConstraints;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@Schema(description = "Request payload to execute a read-only SQL query and render an A2UI surface")
public record ExecuteSqlRequest(
        @Schema(description = "Read-only SELECT or WITH query", example = "SELECT id, title, status, created_at FROM chat_session ORDER BY created_at DESC")
        @NotBlank(message = "sql must not be blank")
        @Size(max = ChatConstraints.MAX_CONTENT_LENGTH, message = "sql must be at most 2000 characters")
        @Pattern(regexp = "^[^\\u0000]*$", message = "sql must not contain null characters")
        String sql,

        @Schema(description = "Optional card title for the rendered SQL table", example = "Danh sách phiên chat")
        @Size(max = ChatConstraints.MAX_TITLE_LENGTH, message = "title must be at most 120 characters")
        @Pattern(regexp = "^[^\\u0000]*$", message = "title must not contain null characters")
        String title
) {
}
