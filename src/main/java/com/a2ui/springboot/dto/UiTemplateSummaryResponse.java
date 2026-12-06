package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.UUID;

public record UiTemplateSummaryResponse(
        UUID id,
        String dbKey,
        String name,
        boolean pinned,
        Instant createdAt,
        Instant updatedAt
) {
}
