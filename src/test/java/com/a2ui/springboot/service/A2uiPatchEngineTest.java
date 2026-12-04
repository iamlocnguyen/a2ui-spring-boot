package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.service.A2uiPatchEngine.AppliedPatchResult;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class A2uiPatchEngineTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiCatalog catalog = new A2uiCatalog(java.util.List.of());
    private final A2uiValidator validator = new A2uiValidator(catalog, mapper);
    private final A2uiPatchEngine engine = new A2uiPatchEngine(catalog, validator, mapper);

    private static final String BASE_CANONICAL_DOC = """
            {
              "version": "0.1",
              "state": { "lamp": "on" },
              "root": {
                "type": "Card",
                "id": "root_card",
                "children": [
                  { "type": "Text", "id": "title_txt", "variant": "title", "text": "Control" },
                  {
                    "type": "Badge",
                    "id": "status_badge",
                    "bind": "lamp",
                    "map": { "on": "Đang bật", "off": "Đã tắt" },
                    "tone": "success"
                  },
                  { "type": "Switch", "id": "lamp_sw", "label": "Đèn", "value": true, "stateKey": "lamp" },
                  { "type": "Button", "id": "save_btn", "label": "Lưu", "action": "save_cfg", "once": true }
                ]
              }
            }
            """;

    @Test
    void appliesStatePatchAndAllFourUiPatchOperationsAtomically() throws Exception {
        // 1. State-only patch (flip lamp on -> off) leaves document untouched
        JsonNode stateOnly = mapper.readTree("""
                { "statePatch": { "set": { "lamp": "off" } } }
                """);
        AppliedPatchResult res1 = engine.apply(
                BASE_CANONICAL_DOC,
                "{\"lamp\":\"on\"}",
                stateOnly,
                Set.of()
        );
        assertThat(res1.statePatch()).isNotNull();
        assertThat(res1.statePatch().set()).containsEntry("lamp", "off");
        assertThat(res1.compactUiPatch()).isEmpty();
        assertThat(res1.nextStateMap()).containsEntry("lamp", "off");

        // 2. UI patch: updateProps + insertChild + replaceNode + removeNode
        JsonNode uiPatch = mapper.readTree("""
                {
                  "uiPatch": [
                    { "op": "updateProps", "id": "status_badge", "props": { "tn": "e" } },
                    { "op": "insertChild", "parentId": "root_card", "index": 1, "node": { "t": "txt", "id": "hint_txt", "x": "Note" } },
                    { "op": "replaceNode", "id": "title_txt", "node": { "t": "txt", "id": "title_txt", "vr": "t", "x": "Smart Control" } },
                    { "op": "removeNode", "id": "hint_txt" }
                  ]
                }
                """);
        AppliedPatchResult res2 = engine.apply(
                res1.nextCanonicalDocJson(),
                res1.nextStateJson(),
                uiPatch,
                Set.of()
        );
        assertThat(res2.statePatch()).isNull();
        assertThat(res2.compactUiPatch()).hasSize(4);

        JsonNode updatedDoc = mapper.readTree(res2.nextCanonicalDocJson());
        JsonNode children = updatedDoc.path("root").path("children");
        assertThat(children).hasSize(4);
        assertThat(children.get(0).path("text").asString()).isEqualTo("Smart Control");
        assertThat(children.get(1).path("tone").asString()).isEqualTo("danger");
        assertThat(res2.nextStateMap()).containsEntry("lamp", "off");
    }

    @Test
    void enforcesS1ThroughS10FailureCasesWithoutPartialMutation() throws Exception {
        String stateJson = "{\"lamp\":\"on\"}";

        // S1: Empty patch
        assertThatThrownBy(() -> engine.apply(BASE_CANONICAL_DOC, stateJson, mapper.readTree("{}"), Set.of()))
                .isInstanceOf(InvalidUiPatchException.class);

        // S1/S4: Missing targetId -> target not found
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"updateProps\",\"id\":\"ghost_id\",\"props\":{\"x\":\"Hi\"}}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("not found");

        // S2: Duplicate id via insertChild
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"insertChild\",\"parentId\":\"root_card\",\"node\":{\"t\":\"txt\",\"id\":\"status_badge\",\"x\":\"Dup\"}}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("Duplicate");

        // S2: > 8 ops
        StringBuilder ops = new StringBuilder("[");
        for (int i = 0; i < 9; i++) {
            if (i > 0) ops.append(',');
            ops.append("{\"op\":\"updateProps\",\"id\":\"title_txt\",\"props\":{\"x\":\"T").append(i).append("\"}}");
        }
        ops.append(']');
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":" + ops + "}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("8");

        // S2: Exceeding depth > 6 via insertChild
        String nested = "{\"t\":\"col\",\"id\":\"d2\",\"c\":[{\"t\":\"col\",\"id\":\"d3\",\"c\":[{\"t\":\"col\",\"id\":\"d4\",\"c\":[{\"t\":\"col\",\"id\":\"d5\",\"c\":[{\"t\":\"col\",\"id\":\"d6\",\"c\":[{\"t\":\"txt\",\"x\":\"TooDeep\"}]}]}]}]}]}";
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"insertChild\",\"parentId\":\"root_card\",\"node\":" + nested + "}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("depth");

        // S3: Prototype pollution key at nested depth
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"statePatch\":{\"set\":{\"__proto__\":\"evil\"}}}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("Forbidden");

        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"updateProps\",\"id\":\"title_txt\",\"props\":{\"constructor\":\"evil\"}}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("Forbidden");

        // S6: Mixed dialect inside patch props/node
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"updateProps\",\"id\":\"title_txt\",\"props\":{\"text\":\"Mixed\"}}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("alias");

        // S8: Null character inside statePatch
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"statePatch\":{\"set\":{\"lamp\":\"on\\u0000x\"}}}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class);

        // S9: Re-enabling / reusing locked once-button id
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"updateProps\",\"id\":\"save_btn\",\"props\":{\"dis\":false}}]}"),
                Set.of("save_btn")
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("locked once-button");

        // S10: Cannot remove root, cannot insert into non-container, cannot unset required bind key without fallback
        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"removeNode\",\"id\":\"root_card\"}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("root");

        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"uiPatch\":[{\"op\":\"insertChild\",\"parentId\":\"title_txt\",\"node\":{\"t\":\"hr\"}}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("not a container");

        assertThatThrownBy(() -> engine.apply(
                BASE_CANONICAL_DOC,
                stateJson,
                mapper.readTree("{\"statePatch\":{\"unset\":[\"lamp\"]}}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("still bound");
    }

    @Test
    void backfillsContainerIdsAndResolvesRootAliasesWithLiteralPrecedence() throws Exception {
        String noIdDoc = """
                {
                  "version": "0.1",
                  "root": {
                    "type": "Card",
                    "children": [
                      { "type": "Text", "text": "Header" },
                      {
                        "type": "Row",
                        "children": [
                          { "type": "Badge", "bind": "booking_status", "label": "Pending" }
                        ]
                      },
                      { "type": "Button", "id": "submit_btn", "label": "Book", "action": "book" }
                    ]
                  }
                }
                """;

        JsonNode insertViaR = mapper.readTree("""
                {
                  "uiPatch": [
                    {
                      "op": "insertChild",
                      "parentId": "r",
                      "index": 1,
                      "node": { "t": "col", "c": [ { "t": "inp", "id": "promo", "l": "Promo" } ] }
                    }
                  ]
                }
                """);
        AppliedPatchResult res = engine.apply(noIdDoc, "{}", insertViaR, Set.of());
        JsonNode updated = mapper.readTree(res.nextCanonicalDocJson());
        assertThat(updated.path("root").path("id").asString()).isEqualTo("root");
        // Existing Row got deterministic container id "c1"
        assertThat(updated.path("root").path("children").get(2).path("id").asString()).isEqualTo("c1");
        // Inserted Column got deterministic container id "c2", while leaf Text still has no forced id
        JsonNode insertedCol = updated.path("root").path("children").get(1);
        assertThat(insertedCol.path("id").asString()).isEqualTo("c2");
        assertThat(updated.path("root").path("children").get(0).has("id")).isFalse();

        // Outgoing compact op is rewritten from "r" to real root id "root" and carries "c2"
        assertThat(res.compactUiPatch()).hasSize(1);
        assertThat(res.compactUiPatch().get(0).path("parentId").asString()).isEqualTo("root");
        assertThat(res.compactUiPatch().get(0).path("node").path("id").asString()).isEqualTo("c2");

        // Removing root via alias "r" or "$root" must be rejected
        assertThatThrownBy(() -> engine.apply(
                noIdDoc,
                "{}",
                mapper.readTree("{\"uiPatch\":[{\"op\":\"removeNode\",\"id\":\"r\"}]}"),
                Set.of()
        )).isInstanceOf(InvalidUiPatchException.class).hasMessageContaining("root");

        // Literal node id "r" on a nested container takes precedence over root alias
        String literalRDoc = """
                {
                  "version": "0.1",
                  "root": {
                    "type": "Card",
                    "id": "root_box",
                    "children": [
                      { "type": "Column", "id": "r", "children": [ { "type": "Divider" } ] }
                    ]
                  }
                }
                """;
        AppliedPatchResult literalRes = engine.apply(
                literalRDoc,
                "{}",
                mapper.readTree("{\"uiPatch\":[{\"op\":\"insertChild\",\"parentId\":\"r\",\"node\":{\"t\":\"txt\",\"x\":\"Inside r\"}}]}"),
                Set.of()
        );
        JsonNode literalUpdated = mapper.readTree(literalRes.nextCanonicalDocJson());
        assertThat(literalUpdated.path("root").path("children")).hasSize(1);
        assertThat(literalUpdated.path("root").path("children").get(0).path("children")).hasSize(2);
    }
}
