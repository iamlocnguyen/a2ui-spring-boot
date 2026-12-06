package com.a2ui.springboot.dto;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

public record TemplateActionResponse(
        UUID templateId,
        String summary,
        JsonNode uiPayload,
        Map<String, Object> state,
        List<String> queryErrors
) {
}
