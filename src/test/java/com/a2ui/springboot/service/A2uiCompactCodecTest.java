package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class A2uiCompactCodecTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiCatalog catalog = new A2uiCatalog(List.of());
    private final A2uiCompactCodec codec = new A2uiCompactCodec(catalog, mapper);
    private final A2uiValidator validator = new A2uiValidator(catalog, mapper);

    @Test
    void roundTripsAll11CoreComponentsOmitsDefaultsAndPreservesValues() throws Exception {
        String compactJson = """
                {
                  "v": 1,
                  "r": {
                    "t": "card",
                    "c": [
                      { "t": "txt", "vr": "t", "x": "col" },
                      { "t": "txt", "x": "txt" },
                      { "t": "hr" },
                      {
                        "t": "col",
                        "c": [
                          { "t": "inp", "id": "col", "l": "lbl", "ph": "btn", "ml": true, "mx": 120, "val": "txt" },
                          { "t": "sw", "id": "sw_id", "l": "Notify", "val": true },
                          { "t": "sel", "id": "sel_id", "l": "Tier", "opt": ["b", "t", "col"], "val": "b" }
                        ]
                      },
                      {
                        "t": "row",
                        "g": "lg",
                        "c": [
                          { "t": "tag", "l": "btn", "tn": "s" },
                          { "t": "spc", "sz": "lg" },
                          { "t": "btn", "id": "btn", "l": "Go", "act": "btn", "onc": true }
                        ]
                      },
                      { "t": "col" }
                    ]
                  }
                }
                """;

        JsonNode rawCompact = mapper.readTree(compactJson);
        String canonicalStr = validator.validateAndCanonicalize(rawCompact);
        JsonNode canonical = mapper.readTree(canonicalStr);

        assertThat(canonical.path("version").asString()).isEqualTo("0.1");
        assertThat(canonical.path("root").path("type").asString()).isEqualTo("Card");

        JsonNode children = canonical.path("root").path("children");
        assertThat(children.get(0).path("variant").asString()).isEqualTo("title");
        assertThat(children.get(0).path("text").asString()).isEqualTo("col");
        assertThat(children.get(1).path("variant").asString()).isEqualTo("body");
        assertThat(children.get(1).path("text").asString()).isEqualTo("txt");
        assertThat(children.get(2).path("type").asString()).isEqualTo("Divider");

        JsonNode colChildren = children.get(3).path("children");
        assertThat(colChildren.get(0).path("id").asString()).isEqualTo("col");
        assertThat(colChildren.get(0).path("placeholder").asString()).isEqualTo("btn");
        assertThat(colChildren.get(0).path("multiline").asBoolean()).isTrue();
        assertThat(colChildren.get(0).path("maxLength").asInt()).isEqualTo(120);
        assertThat(colChildren.get(2).path("options")).hasSize(3);

        JsonNode rowChildren = children.get(4).path("children");
        assertThat(rowChildren.get(0).path("type").asString()).isEqualTo("Badge");
        assertThat(rowChildren.get(0).path("tone").asString()).isEqualTo("success");
        assertThat(rowChildren.get(1).path("type").asString()).isEqualTo("Spacer");
        assertThat(rowChildren.get(1).path("size").asString()).isEqualTo("lg");
        assertThat(rowChildren.get(2).path("action").asString()).isEqualTo("btn");
        assertThat(rowChildren.get(2).path("once").asBoolean()).isTrue();

        // Empty Column without "c" restores empty children array
        assertThat(children.get(5).path("type").asString()).isEqualTo("Column");
        assertThat(children.get(5).path("children")).isEmpty();

        // Re-compacting produces smaller minified JSON and omits default props
        String reCompacted = validator.validateAndCompact(canonical);
        assertThat(reCompacted.length()).isLessThan(canonicalStr.length());

        JsonNode reParsed = mapper.readTree(reCompacted);
        assertThat(reParsed.path("v").asInt()).isEqualTo(1);
        assertThat(reParsed.path("r").path("c").get(1).has("vr")).isFalse();
        assertThat(reParsed.path("r").path("c").get(3).has("g")).isFalse();
        assertThat(reParsed.path("r").path("c").get(5).has("c")).isFalse();

        // Idempotency: compact -> canonical -> compact is identical
        assertThat(validator.validateAndCompact(reParsed)).isEqualTo(reCompacted);

        // Metadata & fallback text work directly on compact node
        assertThat(validator.extractFallbackText(reParsed)).isEqualTo("col");
        A2uiValidator.SurfaceMetadata meta = validator.extractSurfaceMetadata(reParsed);
        assertThat(meta.buttons()).containsKey("btn");
        assertThat(meta.buttons().get("btn").action()).isEqualTo("btn");
        assertThat(meta.buttons().get("btn").once()).isTrue();
        assertThat(meta.inputFields()).containsKeys("col", "sw_id", "sel_id");
    }

    @Test
    void supportsCustomProvidersWithAndWithoutAliasesInCompactModeAndEnforcesBounds() throws Exception {
        A2uiComponentProvider provider = () -> List.of(
                new A2uiComponentSpec(
                        "Rating",
                        "Star rating",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(A2uiPropSpec.integer("stars", 1, 5, 5)),
                        null
                ),
                new A2uiComponentSpec(
                        "Progress",
                        "prog",
                        "Progress bar",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(A2uiPropSpec.integer("percent", 0, 100, 0).withAlias("pct")),
                        null
                )
        );
        A2uiCatalog customCatalog = new A2uiCatalog(List.of(provider));
        A2uiValidator customValidator = new A2uiValidator(customCatalog, mapper);

        JsonNode doc = mapper.readTree("""
                {"v":1,"r":{"t":"col","c":[{"t":"Rating","stars":4},{"t":"prog","pct":75}]}}
                """);
        String compacted = customValidator.validateAndCompact(doc);
        JsonNode parsed = mapper.readTree(compacted);
        assertThat(parsed.path("r").path("c").get(0).path("t").asString()).isEqualTo("Rating");
        assertThat(parsed.path("r").path("c").get(0).path("stars").asInt()).isEqualTo(4);
        assertThat(parsed.path("r").path("c").get(1).path("t").asString()).isEqualTo("prog");
        assertThat(parsed.path("r").path("c").get(1).path("pct").asInt()).isEqualTo(75);

        // Exactly depth 6 passes
        String depth6 = "{\"t\":\"txt\",\"x\":\"leaf\"}";
        for (int i = 1; i < ChatConstraints.MAX_A2UI_DEPTH; i++) {
            depth6 = "{\"t\":\"col\",\"c\":[" + depth6 + "]}";
        }
        assertThat(validator.validateAndCompact(mapper.readTree("{\"v\":1,\"r\":" + depth6 + "}"))).contains("\"v\":1");

        // Depth 7 fails
        String depth7 = "{\"t\":\"col\",\"c\":[" + depth6 + "]}";
        assertInvalid("{\"v\":1,\"r\":" + depth7 + "}");
    }

    @Test
    void rejectsMixedDialectsInvalidVersionsDangerousKeysAndOversizedExpandedPayloads() throws Exception {
        // S1: Mixed dialects & structural collisions
        assertInvalid("{\"v\":1,\"version\":\"0.1\",\"r\":{\"t\":\"hr\"}}");
        assertInvalid("{\"v\":1,\"root\":{\"t\":\"hr\"}}");
        assertInvalid("{\"version\":\"0.1\",\"r\":{\"t\":\"hr\"}}");
        assertInvalid("{\"r\":{\"t\":\"hr\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"col\",\"type\":\"Column\",\"c\":[]}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"col\",\"children\":[]}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"Column\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"x\":\"hi\",\"text\":\"hi\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"text\":\"hi\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"btn\",\"id\":\"b1\",\"l\":\"OK\",\"label\":\"OK\",\"act\":\"go\"}}");

        // S2: Unsupported compact versions & enum rules
        assertInvalid("{\"v\":2,\"r\":{\"t\":\"hr\"}}");
        assertInvalid("{\"v\":\"1\",\"r\":{\"t\":\"hr\"}}");
        assertInvalid("{\"v\":0,\"r\":{\"t\":\"hr\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"x\":\"hi\",\"vr\":\"title\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"x\":\"hi\",\"vr\":\"z\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"tag\",\"l\":\"OK\",\"tn\":\"success\"}}");

        // S6/S9: Prototype pollution / dangerous keys & strict type checks
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"x\":\"hi\",\"__proto__\":{\"a\":1}}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"x\":\"hi\",\"constructor\":\"bad\"}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"txt\",\"x\":\"hi\",\"toString\":\"bad\"}}");
        assertInvalid("{\"version\":\"0.1\",\"root\":{\"type\":\"Text\",\"text\":\"hi\",\"__proto__\":{}}}");
        assertInvalid("{\"v\":1,\"r\":{\"t\":\"sw\",\"id\":\"s1\",\"l\":\"On\",\"val\":\"true\"}}");

        // S2/S8: Compact <= 16KB but expanded canonical > 16KB UTF-8 bytes
        StringBuilder manyNodes = new StringBuilder();
        String item = "{\"t\":\"txt\",\"x\":\"" + "a".repeat(240) + "\"}";
        // 60 nodes max: 1 col + 59? Wait: 1 root + 3 cols + 56 texts = 60 nodes, or use fewer nodes with 950-char text
        // 1 root col + 18 texts * ~950 chars => compact ~17KB, wait: we want compact <= 16KB and canonical > 16KB!
        // With 1 root col + 2 inner cols + 39 Buttons with defaults omitted (~45 bytes compact vs ~100 bytes canonical):
        // Better: 1 root col + 3 inner cols + 56 Buttons/TextInputs? Wait: 56 * 100 = 5.6KB, need > 16KB!
        // Combine 17 Texts (each 900 ASCII bytes = 15,300 bytes) -> compact ~15,650 bytes, canonical adds "variant":"body", "type":"Text" (~35 extra bytes * 17 = ~595 -> ~16,250)!
        manyNodes.append("{\"v\":1,\"r\":{\"t\":\"col\",\"c\":[");
        for (int i = 0; i < 17; i++) {
            if (i > 0) manyNodes.append(',');
            manyNodes.append("{\"t\":\"txt\",\"x\":\"").append("a".repeat(925)).append("\"}");
        }
        manyNodes.append("]}}");
        String borderline = manyNodes.toString();
        assertThat(borderline.getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(ChatConstraints.MAX_A2UI_PAYLOAD_BYTES);
        assertInvalid(borderline);

        // S8: UTF-8 multi-byte Vietnamese check (6000 chars * 3 bytes = 18KB > 16KB)
        StringBuilder utf8 = new StringBuilder("{\"v\":1,\"r\":{\"t\":\"col\",\"c\":[");
        for (int i = 0; i < 10; i++) {
            if (i > 0) utf8.append(',');
            utf8.append("{\"t\":\"txt\",\"x\":\"").append("ệ".repeat(600)).append("\"}");
        }
        utf8.append("]}}");
        assertInvalid(utf8.toString());

        // codec direct check on unknown alias
        assertThatThrownBy(() -> codec.detectFormat(mapper.readTree("[]")))
                .isInstanceOf(LlmException.class);
    }

    private void assertInvalid(String json) throws Exception {
        JsonNode node = mapper.readTree(json);
        assertThatThrownBy(() -> validator.validateAndCompact(node))
                .isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_OUTPUT);
    }
}
