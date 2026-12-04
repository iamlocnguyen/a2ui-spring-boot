package com.a2ui.springboot.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

@Schema(description = "Authoritative snapshot of an A2UI surface (compact v:1 document + flat state + revision)")
public record UiSurfaceSnapshotResponse(
        UUID surfaceMessageId,
        long revision,
        JsonNode document,
        Map<String, Object> state
) {
}
