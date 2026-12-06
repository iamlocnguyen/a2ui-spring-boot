package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public record UiTemplateViewResponse(
        UUID id,
        String dbKey,
        String name,
        boolean pinned,
        JsonNode uiPayload,
        Map<String, Object> state,
        List<String> queryErrors,
        Instant updatedAt
) {
}
