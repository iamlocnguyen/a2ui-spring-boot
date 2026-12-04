package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class A2uiValidatorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final A2uiValidator validator = new A2uiValidator(mapper);

    @Test
    void validatesAndCanonicalizesValidSevenPrimitiveTreeAndStripsExtraProps() {
        JsonNode raw = mapper.readTree("""
                {
                  "version": "0.1",
                  "extraRootProp": "ignored",
                  "root": {
                    "type": "Card",
                    "style": "hacked",
                    "children": [
                      { "type": "Text", "variant": "title", "text": "Đăng ký" },
                      { "type": "Divider" },
                      {
                        "type": "Column",
                        "gap": "md",
                        "children": [
                          { "type": "TextInput", "id": "email", "label": "Email", "maxLength": 100 }
                        ]
                      },
                      {
                        "type": "Row",
                        "gap": "sm",
                        "children": [
                          { "type": "Button", "id": "submit_btn", "label": "Gửi", "action": "submit_form" }
                        ]
                      }
                    ]
                  }
                }
                """);

        String canonical = validator.validateAndCanonicalize(raw);
        JsonNode parsed = mapper.readTree(canonical);
        assertThat(parsed.has("extraRootProp")).isFalse();
        assertThat(parsed.path("root").has("style")).isFalse();
        assertThat(validator.extractFallbackText(parsed)).isEqualTo("Đăng ký");

        A2uiValidator.SurfaceMetadata meta = validator.extractSurfaceMetadata(parsed);
        assertThat(meta.inputMaxLengths()).containsEntry("email", 100);
        assertThat(meta.buttonActions()).containsEntry("submit_btn", "submit_form");
    }

    @Test
    void rejectsUnsupportedPrimitivesDuplicateIdsDepthAndNodeLimits() {
        assertInvalid("""
                {"version":"0.1","root":{"type":"Image","src":"https://evil.test/x.png"}}
                """);
        assertInvalid("""
                {"version":"0.1","root":{"type":"Link","href":"javascript:alert(1)","text":"x"}}
                """);
        assertInvalid("""
                {"version":"0.1","root":{"type":"Column","children":[
                  {"type":"TextInput","id":"same_id"},
                  {"type":"Button","id":"same_id","label":"OK","action":"ok"}
                ]}}
                """);
        assertInvalid("""
                {"version":"0.1","root":{"type":"Button","id":"BadId","label":"OK","action":"ok"}}
                """);
        assertInvalid("""
                {"version":"0.1","root":{"type":"Card","children":[]}}
                """);
        assertInvalid("""
                {"version":"0.1","root":{"type":"Text","text":"hello\\u0000world"}}
                """);

        // Depth 7 (> 6)
        String deep = "{\"type\":\"Text\",\"text\":\"leaf\"}";
        for (int i = 0; i < ChatConstraints.MAX_A2UI_DEPTH; i++) {
            deep = "{\"type\":\"Column\",\"children\":[" + deep + "]}";
        }
        assertInvalid("{\"version\":\"0.1\",\"root\":" + deep + "}");

        // 61 nodes (> 60)
        StringBuilder cols = new StringBuilder();
        for (int c = 0; c < 4; c++) {
            if (c > 0) cols.append(',');
            cols.append("{\"type\":\"Column\",\"children\":[");
            for (int t = 0; t < 15; t++) {
                if (t > 0) cols.append(',');
                cols.append("{\"type\":\"Text\",\"text\":\"x\"}");
            }
            cols.append("]}");
        }
        // 1 root + 4 cols + 60 texts = 65 > 60
        assertInvalid("{\"version\":\"0.1\",\"root\":{\"type\":\"Column\",\"children\":[" + cols + "]}}");
    }

    private void assertInvalid(String json) {
        JsonNode node = mapper.readTree(json);
        assertThatThrownBy(() -> validator.validateAndCanonicalize(node))
                .isInstanceOf(LlmException.class)
                .extracting(e -> ((LlmException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_OUTPUT);
    }
}
