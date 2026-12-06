package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Public metadata for an available user database profile (never exposes connection credentials)")
public record DatabaseInfoResponse(
        String key,
        String label,
        String description,
        String tableName,
        boolean available
) {
}
