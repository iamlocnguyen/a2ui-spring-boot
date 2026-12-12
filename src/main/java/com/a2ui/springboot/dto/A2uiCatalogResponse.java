package com.a2ui.springboot.dto;

import java.util.List;
import java.util.Map;

/**
 * Public A2UI component catalog and protocol alignment descriptor returned by
 * {@code GET /api/a2ui/catalog}.
 *
 * @param specVersion aligned A2UI specification version identifier ({@code 0.9-aligned})
 * @param schemaVersion canonical UI tree schema version ({@code ui.v}) and {@code reactTree.schemaVersion}
 * @param yamlAbbreviations mapping from compact LLM YAML short tags to canonical component types
 * @param sseEvents ordered description of SSE event names emitted by {@code POST /messages/stream}
 * @param components supported client-rendered component definitions and allowed props
 */
public record A2uiCatalogResponse(
        String specVersion,
        int schemaVersion,
        Map<String, String> yamlAbbreviations,
        List<SseEventSpec> sseEvents,
        List<ComponentSpec> components) {

    /**
     * Metadata describing a single Server-Sent Event emitted during streaming turns.
     *
     * @param event SSE event name
     * @param phase execution phase when the event is emitted
     * @param description human-readable summary of payload semantics
     */
    public record SseEventSpec(String event, String phase, String description) {
    }

    /**
     * Metadata describing an allowlisted A2UI component supported by {@code ReactUiConverter} and
     * the React Native {@code DynamicUiRenderer}.
     *
     * @param type canonical A2UI component type
     * @param yamlTag abbreviated tag used in {@code ```a2ui-yaml} prompts
     * @param reactNativeComponent target React Native primitive name
     * @param container whether the component may declare {@code children}
     * @param supportsBind whether the component binds to {@code chat_state} via dot-path
     * @param supportsAction whether the component triggers declarative {@code UiActionRequest} events
     * @param allowedProps allowlisted prop keys preserved by {@code ReactUiConverter}
     */
    public record ComponentSpec(
            String type,
            String yamlTag,
            String reactNativeComponent,
            boolean container,
            boolean supportsBind,
            boolean supportsAction,
            List<String> allowedProps) {
    }
}
