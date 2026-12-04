package com.a2ui.springboot.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

@Schema(description = "Targeted patch envelope carrying independent STATE_PATCH and/or UI_PATCH operations")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record UiPatchEnvelopeResponse(
        UUID surfaceMessageId,
        long fromRevision,
        long toRevision,
        StatePatchDto statePatch,
        List<JsonNode> uiPatch,
        UUID userMessageId,
        ChatMessageResponse userMessage
) {
    public UiPatchEnvelopeResponse(
            UUID surfaceMessageId,
            long fromRevision,
            long toRevision,
            StatePatchDto statePatch,
            List<JsonNode> uiPatch,
            UUID userMessageId
    ) {
        this(surfaceMessageId, fromRevision, toRevision, statePatch, uiPatch, userMessageId, null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record StatePatchDto(
            Map<String, Object> set,
            List<String> unset
    ) {
    }
}
