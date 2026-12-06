package com.a2ui.springboot.service;

import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Registers 6 generic extended A2UI primitives (Metric, Progress, BarChart, Alert, Tabs, Rating).
 */
@Component
public class ExtendedPrimitivesProvider implements A2uiComponentProvider {

    private static final Map<String, String> TONE_ALIASES = Map.of(
            "neutral", "n",
            "success", "s",
            "warning", "w",
            "danger", "d"
    );

    @Override
    public List<A2uiComponentSpec> components() {
        return List.of(
                new A2uiComponentSpec(
                        "Metric",
                        "kpi",
                        "KPI stat tile",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.string("label", true, true, false, 60).withAlias("l"),
                                A2uiPropSpec.string("value", false, true, false, 60).withAlias("val"),
                                A2uiPropSpec.string("delta", false, true, false, 32).withAlias("d"),
                                A2uiPropSpec.enumOf("tone", "neutral", "neutral", "success", "warning", "danger")
                                        .withAlias("tn")
                                        .withEnumAliases(TONE_ALIASES),
                                A2uiPropSpec.identifier("bind", false).withAlias("b")
                        ),
                        props -> {
                            boolean hasVal = props.containsKey("value") && !props.get("value").isNull();
                            boolean hasBind = props.containsKey("bind") && !props.get("bind").isNull();
                            if (!hasVal && !hasBind) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Metric requires either 'value' or 'bind'");
                            }
                        }
                ),
                new A2uiComponentSpec(
                        "Progress",
                        "prg",
                        "Horizontal progress bar",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.string("label", false, true, false, 60).withAlias("l"),
                                A2uiPropSpec.requiredInteger("value", 0, 1_000_000).withAlias("val"),
                                A2uiPropSpec.integer("max", 1, 1_000_000, 100).withAlias("mx"),
                                A2uiPropSpec.enumOf("tone", "neutral", "neutral", "success", "warning", "danger")
                                        .withAlias("tn")
                                        .withEnumAliases(TONE_ALIASES)
                        ),
                        props -> {
                            if (!props.containsKey("value") || props.get("value").isNull()) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Progress requires 'value'");
                            }
                        }
                ),
                new A2uiComponentSpec(
                        "BarChart",
                        "bar",
                        "Horizontal bar chart",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.string("label", false, true, false, 80).withAlias("l"),
                                A2uiPropSpec.labelNumberPairs("items", 12, 32, 1_000_000_000).withAlias("it"),
                                A2uiPropSpec.enumOf("tone", "neutral", "neutral", "success", "warning", "danger")
                                        .withAlias("tn")
                                        .withEnumAliases(TONE_ALIASES)
                        ),
                        null
                ),
                new A2uiComponentSpec(
                        "Alert",
                        "alrt",
                        "Highlighted callout banner",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.string("label", false, true, false, 80).withAlias("l"),
                                A2uiPropSpec.string("text", true, true, true, 400).withAlias("x"),
                                A2uiPropSpec.enumOf("tone", "neutral", "neutral", "success", "warning", "danger")
                                        .withAlias("tn")
                                        .withEnumAliases(TONE_ALIASES)
                        ),
                        null
                ),
                new A2uiComponentSpec(
                        "Tabs",
                        "tab",
                        "Interactive tab selector",
                        true,
                        ChildPolicy.NONE,
                        0,
                        InputKind.OPTION,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.options("options", true, 6, 32).withAlias("opt"),
                                A2uiPropSpec.string("value", false, true, false, 32).withAlias("val"),
                                A2uiPropSpec.identifier("stateKey", false).withAlias("k")
                        ),
                        props -> {
                            JsonNode opts = props.get("options");
                            if (opts == null || !opts.isArray() || opts.size() < 2) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Tabs requires at least 2 options");
                            }
                            Set<String> seen = new HashSet<>();
                            for (JsonNode opt : opts) {
                                String s = opt.asString();
                                if (!seen.add(s)) {
                                    throw new LlmException(ErrorCode.INVALID_OUTPUT, "Tabs options must be unique");
                                }
                            }
                            JsonNode valNode = props.get("value");
                            if (valNode != null && !valNode.isNull() && !seen.contains(valNode.asString())) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Tabs value must match one of options");
                            }
                        }
                ),
                new A2uiComponentSpec(
                        "Rating",
                        "rtg",
                        "Interactive or read-only star rating",
                        true,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NUMBER,
                        false,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.string("label", false, true, false, 60).withAlias("l"),
                                A2uiPropSpec.integer("value", 0, 10, 0).withAlias("val"),
                                A2uiPropSpec.integer("max", 1, 10, 5).withAlias("mx"),
                                A2uiPropSpec.bool("readOnly", false).withAlias("ro"),
                                A2uiPropSpec.identifier("stateKey", false).withAlias("k")
                        ),
                        props -> {
                            int val = props.containsKey("value") ? props.get("value").asInt(0) : 0;
                            int max = props.containsKey("max") ? props.get("max").asInt(5) : 5;
                            if (val > max) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Rating value cannot exceed max (" + max + ")");
                            }
                            boolean ro = props.containsKey("readOnly") && props.get("readOnly").asBoolean(false);
                            boolean hasKey = props.containsKey("stateKey") && !props.get("stateKey").isNull();
                            if (ro && hasKey) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Read-only Rating must not specify stateKey");
                            }
                        }
                )
        );
    }
}
