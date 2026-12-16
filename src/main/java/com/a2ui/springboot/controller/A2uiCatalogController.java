package com.a2ui.springboot.controller;

import com.a2ui.springboot.dto.A2uiCatalogResponse;
import com.a2ui.springboot.dto.A2uiCatalogResponse.ComponentSpec;
import com.a2ui.springboot.dto.A2uiCatalogResponse.SseEventSpec;
import com.a2ui.springboot.service.ReactUiConverter;
import com.a2ui.springboot.service.UiValidator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the supported A2UI component catalog and v0.9-aligned streaming event contract at
 * {@code GET /api/a2ui/catalog}.
 */
@RestController
@RequestMapping("/api/a2ui")
public class A2uiCatalogController {

    /** Stable catalog identifier referenced by {@code createSurface} SSE events. */
    public static final String CATALOG_ID = "a2ui-rn-v1";

    private static final A2uiCatalogResponse CATALOG = buildCatalog();

    /**
     * Returns the read-only A2UI component catalog, YAML short-tag dictionary, and SSE event schema.
     *
     * @return {@code 200 OK} with {@link A2uiCatalogResponse}
     */
    @GetMapping("/catalog")
    public ResponseEntity<A2uiCatalogResponse> getCatalog() {
        return ResponseEntity.ok(CATALOG);
    }

    private static A2uiCatalogResponse buildCatalog() {
        Map<String, String> abbreviations = new LinkedHashMap<>();
        abbreviations.put("col", "column");
        abbreviations.put("row", "row");
        abbreviations.put("card", "card");
        abbreviations.put("lst", "list");
        abbreviations.put("txt", "text");
        abbreviations.put("ip", "textInput");
        abbreviations.put("btn", "button");
        abbreviations.put("sw", "switch");
        abbreviations.put("sel", "select");
        abbreviations.put("img", "image");

        List<SseEventSpec> sseEvents = List.of(
                new SseEventSpec("userMessage", "Phase 2 start", "Saved user MessageResponse"),
                new SseEventSpec("delta", "Phase 2 streaming", "Incremental prose fragment { text } outside YAML fence"),
                new SseEventSpec("status", "Phase 2 status", "Lifecycle phase hints: building_ui, repairing_ui, ui_skipped"),
                new SseEventSpec("createSurface", "Phase 3 committed", "A2UI v0.9 surface creation { surfaceId, catalogId }"),
                new SseEventSpec("updateComponents", "Phase 3 committed", "A2UI v0.9 full component tree update { surfaceId, ui }"),
                new SseEventSpec("patchComponents", "Phase 3 committed", "Incremental UI patch operations { surfaceId, patch }"),
                new SseEventSpec("updateDataModel", "Phase 3 committed", "A2UI v0.9 full state data model update { surfaceId, state }"),
                new SseEventSpec("patchDataModel", "Phase 3 committed", "Incremental RFC 7386 state merge patch { surfaceId, patch }"),
                new SseEventSpec("done", "Turn finished", "Complete SendMessageResponse { userMessage, aiMessage, ui, state, uiPatch, statePatch }"),
                new SseEventSpec("error", "Phase 2/3 failure", "Standard ApiErrorResponse JSON payload"));

        List<ComponentSpec> components = List.of(
                new ComponentSpec("column", "col", "View", true, false, false, List.of("style")),
                new ComponentSpec("row", "row", "View", true, false, false, List.of("style")),
                new ComponentSpec("card", "card", "View", true, false, false, List.of("title", "variant", "style")),
                new ComponentSpec("list", "lst", "View", true, true, false, List.of("style")),
                new ComponentSpec("text", "txt", "Text", false, true, false, List.of("text", "numberOfLines", "variant", "style")),
                new ComponentSpec("textInput", "ip", "TextInput", false, true, false, List.of("label", "placeholder", "multiline", "secureTextEntry", "editable", "maxLength", "keyboardType", "style")),
                new ComponentSpec("button", "btn", "Pressable", false, false, true, List.of("label", "variant", "disabled", "style")),
                new ComponentSpec("switch", "sw", "Switch", false, true, false, List.of("label", "disabled", "style")),
                new ComponentSpec("select", "sel", "Select", false, true, false, List.of("label", "placeholder", "disabled", "options", "style")),
                new ComponentSpec("image", "img", "Image", false, true, false, List.of("src", "alt", "resizeMode", "style")));

        return new A2uiCatalogResponse(
                "0.9-aligned",
                Math.max(UiValidator.SUPPORTED_UI_VERSION, ReactUiConverter.REACT_TREE_SCHEMA_VERSION),
                abbreviations,
                sseEvents,
                components);
    }
}
