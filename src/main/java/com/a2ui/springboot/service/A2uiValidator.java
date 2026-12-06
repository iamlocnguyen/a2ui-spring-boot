package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Registry-driven validator that canonicalizes A2UI trees against A2uiCatalog.
 */
@Component
public class A2uiValidator {

    public static final String VERSION = "0.1";
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");

    private final A2uiCatalog catalog;
    private final ObjectMapper objectMapper;
    private final A2uiCompactCodec compactCodec;

    public A2uiValidator(ObjectMapper objectMapper) {
        this(new A2uiCatalog(List.of()), objectMapper);
    }

    @Autowired
    public A2uiValidator(A2uiCatalog catalog, ObjectMapper objectMapper) {
        this.catalog = catalog;
        this.objectMapper = objectMapper;
        this.compactCodec = new A2uiCompactCodec(catalog, objectMapper);
    }

    A2uiCatalog catalog() {
        return catalog;
    }

    public record InputFieldSpec(
            InputKind kind,
            int maxLength,
            Set<String> allowedOptions
    ) {
    }

    public record ButtonSpec(
            String action,
            boolean once,
            boolean disabled
    ) {
        public ButtonSpec(String action, boolean once) {
            this(action, once, false);
        }
    }

    public record SurfaceMetadata(
            Map<String, InputFieldSpec> inputFields,
            Map<String, Integer> inputMaxLengths,
            Map<String, String> buttonActions,
            Map<String, ButtonSpec> buttons,
            Set<String> requiredBindKeys
    ) {
        public SurfaceMetadata(
                Map<String, InputFieldSpec> inputFields,
                Map<String, Integer> inputMaxLengths,
                Map<String, String> buttonActions,
                Map<String, ButtonSpec> buttons
        ) {
            this(inputFields, inputMaxLengths, buttonActions, buttons, Set.of());
        }
    }

    public String validateAndCanonicalize(JsonNode raw) {
        ObjectNode canonicalDoc = validateToCanonicalObject(raw);
        return objectMapper.writeValueAsString(canonicalDoc);
    }

    public String validateAndCompact(JsonNode raw) {
        ObjectNode canonicalDoc = validateToCanonicalObject(raw);
        ObjectNode compactDoc = compactCodec.toCompact(canonicalDoc);
        String serialized = objectMapper.writeValueAsString(compactDoc);
        if (serialized.getBytes(StandardCharsets.UTF_8).length > ChatConstraints.MAX_A2UI_PAYLOAD_BYTES) {
            throw invalid("Compact A2UI payload exceeds 16KB limit");
        }
        return serialized;
    }

    public String compactForContext(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            JsonNode tree = objectMapper.readTree(rawJson);
            return validateAndCompact(tree);
        } catch (Exception ex) {
            return null;
        }
    }

    private ObjectNode validateToCanonicalObject(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            throw invalid("A2UI payload must be a JSON object");
        }
        if (compactCodec.detectFormat(raw) == A2uiCompactCodec.DocumentFormat.COMPACT_V1) {
            String rawCompact = objectMapper.writeValueAsString(raw);
            if (rawCompact.getBytes(StandardCharsets.UTF_8).length > ChatConstraints.MAX_A2UI_PAYLOAD_BYTES) {
                throw invalid("Compact A2UI payload exceeds 16KB limit");
            }
        }
        JsonNode canonicalInput = compactCodec.toCanonical(raw);
        JsonNode rootNode = canonicalInput.get("root");
        if (rootNode == null || !rootNode.isObject()) {
            throw invalid("A2UI payload must contain a 'root' object");
        }

        ValidationState state = new ValidationState();
        ObjectNode canonicalRoot = canonicalizeNode(rootNode, 1, state);

        ObjectNode canonicalDoc = objectMapper.createObjectNode();
        canonicalDoc.put("version", VERSION);
        ObjectNode canonicalState = canonicalizeInitialStateObject(canonicalInput.get("state"));
        if (canonicalState != null && !canonicalState.isEmpty()) {
            canonicalDoc.set("state", canonicalState);
        }
        canonicalDoc.set("root", canonicalRoot);

        String serialized = objectMapper.writeValueAsString(canonicalDoc);
        if (serialized.getBytes(StandardCharsets.UTF_8).length > ChatConstraints.MAX_A2UI_PAYLOAD_BYTES) {
            throw invalid("A2UI payload exceeds 16KB limit");
        }
        return canonicalDoc;
    }

    public ObjectNode toCompactObject(JsonNode canonicalDoc) {
        return compactCodec.toCompact(canonicalDoc);
    }

    public JsonNode toCanonicalObject(JsonNode raw) {
        return validateToCanonicalObject(raw);
    }

    public Map<String, Object> extractInitialState(JsonNode doc) {
        Map<String, Object> state = new LinkedHashMap<>();
        if (doc == null || !doc.isObject()) {
            return state;
        }
        JsonNode canonical = compactCodec.toCanonical(doc);
        JsonNode stateNode = canonical.get("state");
        if (stateNode != null && stateNode.isObject()) {
            for (Map.Entry<String, JsonNode> entry : stateNode.properties()) {
                state.put(entry.getKey(), jsonValueToJava(entry.getValue()));
            }
        }
        collectDefaultControlState(canonical.get("root"), state);
        return state;
    }

    public Map<String, Object> validateStateObject(JsonNode stateNode) {
        if (stateNode == null || stateNode.isNull()) {
            return new LinkedHashMap<>();
        }
        if (!stateNode.isObject()) {
            throw invalid("State must be a JSON object");
        }
        A2uiCompactCodec.rejectDangerousKeysDeep(stateNode, 1);
        if (stateNode.size() > ChatConstraints.MAX_STATE_KEYS) {
            throw invalid("State exceeds max keys limit (" + ChatConstraints.MAX_STATE_KEYS + ")");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : stateNode.properties()) {
            String key = validateStateKey(entry.getKey());
            out.put(key, validateStatePrimitive(key, entry.getValue()));
        }
        String serialized = objectMapper.writeValueAsString(out);
        if (serialized.getBytes(StandardCharsets.UTF_8).length > ChatConstraints.MAX_STATE_BYTES) {
            throw invalid("State exceeds 4KB limit");
        }
        return out;
    }

    public String validateStateKey(String key) {
        if (key == null || !ID_PATTERN.matcher(key).matches()) {
            throw invalid("Invalid state key: " + key);
        }
        return key;
    }

    public Object validateStatePrimitive(String key, JsonNode val) {
        if (val == null || val.isNull()) {
            throw invalid("State value for '" + key + "' must not be null");
        }
        if (val.isString()) {
            return validateString(val.asString(), key, 500, true);
        }
        if (val.isBoolean()) {
            return val.asBoolean();
        }
        if (val.isNumber()) {
            double d = val.asDouble();
            if (!Double.isFinite(d)) {
                throw invalid("State number for '" + key + "' must be finite");
            }
            if (val.isInt()) {
                return val.asInt();
            }
            if (val.isLong()) {
                return val.asLong();
            }
            return d;
        }
        throw invalid("State value for '" + key + "' must be string, boolean, or number");
    }

    public String extractFallbackText(JsonNode doc) {
        if (doc == null || !doc.isObject()) {
            return "Giao diện A2UI";
        }
        JsonNode canonical = compactCodec.toCanonical(doc);
        String first = findFirstText(canonical.get("root"));
        if (first == null || first.isBlank()) {
            return "Giao diện A2UI";
        }
        String stripped = first.strip();
        return stripped.length() > ChatConstraints.MAX_CONTENT_LENGTH
                ? stripped.substring(0, ChatConstraints.MAX_CONTENT_LENGTH)
                : stripped;
    }

    public SurfaceMetadata extractSurfaceMetadata(JsonNode doc) {
        Map<String, InputFieldSpec> inputs = new HashMap<>();
        Map<String, Integer> legacyMaxLengths = new HashMap<>();
        Map<String, String> legacyButtonActions = new HashMap<>();
        Map<String, ButtonSpec> buttons = new HashMap<>();
        Set<String> requiredBindKeys = new HashSet<>();
        if (doc != null && doc.isObject()) {
            JsonNode canonical = compactCodec.toCanonical(doc);
            collectMetadata(canonical.get("root"), inputs, legacyMaxLengths, legacyButtonActions, buttons, requiredBindKeys);
        }
        return new SurfaceMetadata(
                Map.copyOf(inputs),
                Map.copyOf(legacyMaxLengths),
                Map.copyOf(legacyButtonActions),
                Map.copyOf(buttons),
                Set.copyOf(requiredBindKeys)
        );
    }

    private ObjectNode canonicalizeNode(JsonNode node, int depth, ValidationState state) {
        if (depth > ChatConstraints.MAX_A2UI_DEPTH) {
            throw invalid("A2UI tree depth exceeds " + ChatConstraints.MAX_A2UI_DEPTH);
        }
        state.nodeCount++;
        if (state.nodeCount > ChatConstraints.MAX_A2UI_NODES) {
            throw invalid("A2UI node count exceeds " + ChatConstraints.MAX_A2UI_NODES);
        }
        if (node == null || !node.isObject()) {
            throw invalid("A2UI node must be an object");
        }

        String type = requireIdentifierLikeType(node);
        A2uiComponentSpec spec = catalog.require(type);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("type", spec.name());

        if (spec.requiresId()) {
            String id = requireId(node, "id", state);
            out.put("id", id);
        } else if (node.has("id") && !node.get("id").isNull()) {
            String id = requireId(node, "id", state);
            out.put("id", id);
        }

        Map<String, JsonNode> canonicalProps = new LinkedHashMap<>();
        for (A2uiPropSpec propSpec : spec.props().values()) {
            JsonNode valueNode = canonicalizeProp(node.get(propSpec.name()), propSpec);
            if (valueNode != null) {
                canonicalProps.put(propSpec.name(), valueNode);
                out.set(propSpec.name(), valueNode);
            }
        }

        if (spec.propsValidator() != null) {
            spec.propsValidator().validate(canonicalProps);
        }

        if (spec.childPolicy() != ChildPolicy.NONE) {
            ArrayNode canonicalChildren = canonicalizeChildren(node, spec, depth, state);
            out.set("children", canonicalChildren);
        }

        return out;
    }

    private ArrayNode canonicalizeChildren(
            JsonNode node,
            A2uiComponentSpec spec,
            int depth,
            ValidationState state
    ) {
        JsonNode childrenNode = node.get("children");
        if (childrenNode == null || !childrenNode.isArray()) {
            throw invalid(spec.name() + " must have a 'children' array");
        }
        if (spec.childPolicy() == ChildPolicy.REQUIRED && childrenNode.isEmpty()) {
            throw invalid(spec.name() + " must have at least 1 child");
        }
        if (childrenNode.size() > spec.maxChildren()) {
            throw invalid(spec.name() + " children count exceeds " + spec.maxChildren());
        }
        ArrayNode canonicalChildren = objectMapper.createArrayNode();
        for (JsonNode child : childrenNode) {
            canonicalChildren.add(canonicalizeNode(child, depth + 1, state));
        }
        return canonicalChildren;
    }

    private JsonNode canonicalizeProp(JsonNode rawVal, A2uiPropSpec prop) {
        if (rawVal == null || rawVal.isNull()) {
            if (prop.required()) {
                throw invalid("Missing required field '" + prop.name() + "'");
            }
            return defaultNode(prop.defaultValue());
        }

        return switch (prop.type()) {
            case STRING -> {
                if (!rawVal.isString()) {
                    throw invalid("Field '" + prop.name() + "' must be a string");
                }
                int maxLen = prop.maxLength() != null ? prop.maxLength() : 1000;
                String s = validateString(rawVal.asString(), prop.name(), maxLen, prop.allowNewlines());
                if (prop.nonBlank() && s.isBlank()) {
                    throw invalid("Field '" + prop.name() + "' must not be blank");
                }
                yield objectMapper.getNodeFactory().stringNode(s);
            }
            case IDENTIFIER -> {
                if (!rawVal.isString()) {
                    throw invalid("Field '" + prop.name() + "' must be a string");
                }
                String s = validateString(rawVal.asString(), prop.name(), 32, false);
                if (!ID_PATTERN.matcher(s).matches()) {
                    throw invalid("Invalid identifier for '" + prop.name() + "': " + s);
                }
                yield objectMapper.getNodeFactory().stringNode(s);
            }
            case BOOLEAN -> {
                if (!rawVal.isBoolean()) {
                    throw invalid("Field '" + prop.name() + "' must be a boolean");
                }
                yield objectMapper.getNodeFactory().booleanNode(rawVal.asBoolean());
            }
            case INTEGER -> {
                if (!rawVal.isInt() && !rawVal.isLong()) {
                    throw invalid("Field '" + prop.name() + "' must be an integer");
                }
                long val = rawVal.asLong();
                if (val < prop.minInt() || val > prop.maxInt()) {
                    throw invalid("Field '" + prop.name() + "' out of range");
                }
                yield objectMapper.getNodeFactory().numberNode((int) val);
            }
            case ENUM -> {
                if (!rawVal.isString()) {
                    throw invalid("Field '" + prop.name() + "' must be a string");
                }
                String s = rawVal.asString();
                if (!prop.allowedValues().contains(s)) {
                    throw invalid("Invalid value for '" + prop.name() + "': " + s);
                }
                yield objectMapper.getNodeFactory().stringNode(s);
            }
            case OPTIONS -> {
                if (!rawVal.isArray() || rawVal.isEmpty() || rawVal.size() > prop.maxItems()) {
                    throw invalid("Field '" + prop.name() + "' must be a non-empty array");
                }
                int maxLen = prop.maxLength() != null ? prop.maxLength() : 60;
                ArrayNode arr = objectMapper.createArrayNode();
                for (JsonNode item : rawVal) {
                    if (!item.isString()) {
                        throw invalid("Option in '" + prop.name() + "' must be a string");
                    }
                    String s = validateString(item.asString(), prop.name(), maxLen, false);
                    if (s.isBlank()) {
                        throw invalid("Option in '" + prop.name() + "' must not be blank");
                    }
                    arr.add(s);
                }
                yield arr;
            }
            case STRING_MAP -> {
                if (!rawVal.isObject() || rawVal.isEmpty() || rawVal.size() > prop.maxItems()) {
                    throw invalid("Field '" + prop.name() + "' must be a non-empty map (1.." + prop.maxItems() + " entries)");
                }
                A2uiCompactCodec.rejectDangerousKeysDeep(rawVal, 1);
                int maxLen = prop.maxLength() != null ? prop.maxLength() : 60;
                ObjectNode mapNode = objectMapper.createObjectNode();
                for (Map.Entry<String, JsonNode> entry : rawVal.properties()) {
                    String k = validateString(entry.getKey(), prop.name() + ".key", maxLen, false);
                    if (k.isBlank()) {
                        throw invalid("Map key in '" + prop.name() + "' must not be blank");
                    }
                    JsonNode vNode = entry.getValue();
                    if (vNode == null || !vNode.isString()) {
                        throw invalid("Map value in '" + prop.name() + "' must be a string");
                    }
                    String v = validateString(vNode.asString(), prop.name() + ".value", maxLen, false);
                    if (prop.nonBlank() && v.isBlank()) {
                        throw invalid("Map value in '" + prop.name() + "' must not be blank");
                    }
                    mapNode.put(k, v);
                }
                yield mapNode;
            }
            case TABLE_COLUMNS -> canonicalizeTableColumns(rawVal, prop);
            case TABLE_ROWS -> canonicalizeTableRows(rawVal, prop);
            case LABEL_NUMBER_PAIRS -> canonicalizeLabelNumberPairs(rawVal, prop);
        };
    }

    private ArrayNode canonicalizeLabelNumberPairs(JsonNode rawVal, A2uiPropSpec prop) {
        if (!rawVal.isArray() || rawVal.isEmpty()) {
            throw invalid(prop.name() + " must be a non-empty array of [label, number] pairs");
        }
        int maxItems = prop.maxItems() != null ? prop.maxItems() : 12;
        if (rawVal.size() > maxItems) {
            throw invalid(prop.name() + " exceeds max " + maxItems + " items");
        }
        int maxLabelLen = prop.maxLength() != null ? prop.maxLength() : 32;
        double minVal = prop.minInt() != null ? prop.minInt() : 0.0;
        double maxVal = prop.maxInt() != null ? prop.maxInt() : 1_000_000_000.0;

        ArrayNode out = objectMapper.createArrayNode();
        for (int i = 0; i < rawVal.size(); i++) {
            JsonNode pair = rawVal.get(i);
            if (pair == null || !pair.isArray() || pair.size() != 2) {
                throw invalid(prop.name() + "[" + i + "] must be [label, number]");
            }
            JsonNode labelNode = pair.get(0);
            JsonNode numNode = pair.get(1);
            if (labelNode == null || !labelNode.isString()) {
                throw invalid(prop.name() + "[" + i + "] label must be a string");
            }
            String label = validateString(labelNode.asString(), prop.name() + ".label", maxLabelLen, false).strip();
            if (label.isEmpty()) {
                throw invalid(prop.name() + "[" + i + "] label must not be blank");
            }
            if (numNode == null || !numNode.isNumber()) {
                throw invalid(prop.name() + "[" + i + "] value must be a finite number");
            }
            double val = numNode.doubleValue();
            if (!Double.isFinite(val) || val < minVal || val > maxVal) {
                throw invalid(prop.name() + "[" + i + "] value out of range [" + minVal + ", " + maxVal + "]");
            }
            ArrayNode pairOut = objectMapper.createArrayNode();
            pairOut.add(label);
            if (numNode.isIntegralNumber()) {
                pairOut.add(numNode.longValue());
            } else {
                pairOut.add(numNode.decimalValue().stripTrailingZeros());
            }
            out.add(pairOut);
        }
        return out;
    }

    private ArrayNode canonicalizeTableColumns(JsonNode rawVal, A2uiPropSpec prop) {
        int maxCols = prop.maxItems() != null ? prop.maxItems() : 12;
        int maxNameLen = prop.maxLength() != null ? prop.maxLength() : 40;
        if (!rawVal.isArray() || rawVal.isEmpty() || rawVal.size() > maxCols) {
            throw invalid("Field '" + prop.name() + "' must contain 1.." + maxCols + " columns");
        }
        ArrayNode outCols = objectMapper.createArrayNode();
        for (JsonNode colNode : rawVal) {
            if (!colNode.isArray() || colNode.size() != 2 || !colNode.get(0).isString() || !colNode.get(1).isString()) {
                throw invalid("Each column in '" + prop.name() + "' must be [name, typeHint]");
            }
            String colName = validateString(colNode.get(0).asString(), prop.name() + ".name", maxNameLen, false);
            if (colName.isBlank()) {
                throw invalid("Column name must not be blank");
            }
            String hint = colNode.get(1).asString();
            if (!Set.of("s", "n", "o", "j", "d", "b", "u").contains(hint)) {
                throw invalid("Unsupported column typeHint: " + hint);
            }
            ArrayNode pair = objectMapper.createArrayNode();
            pair.add(colName);
            pair.add(hint);
            outCols.add(pair);
        }
        return outCols;
    }

    private ArrayNode canonicalizeTableRows(JsonNode rawVal, A2uiPropSpec prop) {
        int maxRows = prop.maxItems() != null ? prop.maxItems() : 50;
        int maxCellLen = prop.maxLength() != null ? prop.maxLength() : 120;
        if (!rawVal.isArray() || rawVal.size() > maxRows) {
            throw invalid("Field '" + prop.name() + "' must contain 0.." + maxRows + " rows");
        }
        ArrayNode outRows = objectMapper.createArrayNode();
        for (JsonNode rowNode : rawVal) {
            if (!rowNode.isArray()) {
                throw invalid("Each row in '" + prop.name() + "' must be an array");
            }
            ArrayNode outRow = objectMapper.createArrayNode();
            for (JsonNode cell : rowNode) {
                if (cell == null || cell.isNull()) {
                    outRow.addNull();
                } else if (cell.isBoolean()) {
                    outRow.add(cell.asBoolean());
                } else if (cell.isNumber()) {
                    double d = cell.asDouble();
                    if (!Double.isFinite(d)) {
                        throw invalid("Table numeric cell must be finite");
                    }
                    outRow.add(cell);
                } else if (cell.isString()) {
                    String text = validateString(cell.asString(), prop.name() + ".cell", maxCellLen, true);
                    outRow.add(text);
                } else {
                    throw invalid("Table cells must be scalar (string, number, boolean, or null)");
                }
            }
            outRows.add(outRow);
        }
        return outRows;
    }

    private JsonNode defaultNode(Object defaultVal) {
        if (defaultVal == null) {
            return null;
        }
        if (defaultVal instanceof Boolean b) {
            return objectMapper.getNodeFactory().booleanNode(b);
        }
        if (defaultVal instanceof Integer i) {
            return objectMapper.getNodeFactory().numberNode(i);
        }
        return objectMapper.getNodeFactory().stringNode(defaultVal.toString());
    }

    private String requireIdentifierLikeType(JsonNode node) {
        JsonNode typeNode = node.get("type");
        if (typeNode == null || !typeNode.isString()) {
            throw invalid("Field 'type' must be a string");
        }
        String type = validateString(typeNode.asString(), "type", 64, false);
        if (type.isBlank()) {
            throw invalid("Field 'type' must not be blank");
        }
        return type;
    }

    private String requireId(JsonNode node, String field, ValidationState state) {
        JsonNode child = node.get(field);
        if (child == null || !child.isString()) {
            throw invalid("Field '" + field + "' must be a string");
        }
        String id = validateString(child.asString(), field, 32, false);
        if (!ID_PATTERN.matcher(id).matches()) {
            throw invalid("Invalid identifier for '" + field + "': " + id);
        }
        if (!state.usedIds.add(id)) {
            throw invalid("Duplicate component id: " + id);
        }
        return id;
    }

    private String validateString(String value, String field, int maxLen, boolean allowNewlines) {
        if (value.length() > maxLen) {
            throw invalid("Field '" + field + "' exceeds max length " + maxLen);
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\u0000') {
                throw invalid("Field '" + field + "' contains null character");
            }
            if (Character.isISOControl(c)) {
                if (allowNewlines && (c == '\n' || c == '\r' || c == '\t')) {
                    continue;
                }
                throw invalid("Field '" + field + "' contains control character");
            }
        }
        return value;
    }

    private String findFirstText(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        if ("Text".equals(node.path("type").asString(""))) {
            String text = node.path("text").asString("");
            if (!text.isBlank()) {
                return text;
            }
            String bind = node.path("bind").asString("");
            return bind.isBlank() ? "" : "[" + bind + "]";
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                String found = findFirstText(child);
                if (found != null && !found.isBlank()) {
                    return found;
                }
            }
        }
        return null;
    }

    private void collectMetadata(
            JsonNode node,
            Map<String, InputFieldSpec> inputs,
            Map<String, Integer> legacyMaxLengths,
            Map<String, String> legacyButtonActions,
            Map<String, ButtonSpec> buttons,
            Set<String> requiredBindKeys
    ) {
        if (node == null || !node.isObject()) {
            return;
        }
        String type = node.path("type").asString("");
        A2uiComponentSpec spec = catalog.all().stream()
                .filter(s -> s.name().equals(type))
                .findFirst()
                .orElse(null);

        if (spec != null) {
            String id = node.path("id").asString("");
            if (!id.isEmpty()) {
                if (spec.inputKind() != InputKind.NONE) {
                    int maxLen = node.path("maxLength").asInt(200);
                    Set<String> options = new HashSet<>();
                    JsonNode optsNode = node.get("options");
                    if (optsNode != null && optsNode.isArray()) {
                        for (JsonNode o : optsNode) {
                            options.add(o.asString());
                        }
                    }
                    InputFieldSpec fieldSpec = new InputFieldSpec(spec.inputKind(), maxLen, Set.copyOf(options));
                    inputs.put(id, fieldSpec);
                    String stateKey = node.path("stateKey").asString("");
                    if (!stateKey.isEmpty() && !stateKey.equals(id)) {
                        inputs.put(stateKey, fieldSpec);
                    }
                    legacyMaxLengths.put(id, maxLen);
                }
                if (spec.isActionTrigger()) {
                    String action = node.path("action").asString("");
                    boolean once = node.path("once").asBoolean(false);
                    boolean disabled = node.path("disabled").asBoolean(false);
                    legacyButtonActions.put(id, action);
                    buttons.put(id, new ButtonSpec(action, once, disabled));
                }
            }
            String bindKey = node.path("bind").asString("");
            if (!bindKey.isEmpty()) {
                boolean hasStaticFallback = !node.path("text").asString("").isEmpty()
                        || !node.path("label").asString("").isEmpty();
                if (!hasStaticFallback) {
                    requiredBindKeys.add(bindKey);
                }
            }
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                collectMetadata(child, inputs, legacyMaxLengths, legacyButtonActions, buttons, requiredBindKeys);
            }
        }
    }

    private ObjectNode canonicalizeInitialStateObject(JsonNode rawState) {
        if (rawState == null || rawState.isNull()) {
            return null;
        }
        Map<String, Object> validated = validateStateObject(rawState);
        if (validated.isEmpty()) {
            return null;
        }
        ObjectNode out = objectMapper.createObjectNode();
        for (Map.Entry<String, Object> entry : validated.entrySet()) {
            out.set(entry.getKey(), objectMapper.valueToTree(entry.getValue()));
        }
        return out;
    }

    private void collectDefaultControlState(JsonNode node, Map<String, Object> state) {
        if (node == null || !node.isObject()) {
            return;
        }
        String id = node.path("id").asString("");
        String stateKey = node.path("stateKey").asString("");
        String effectiveKey = !stateKey.isEmpty() ? stateKey : id;
        if (!effectiveKey.isEmpty() && node.has("value") && !node.get("value").isNull()) {
            state.putIfAbsent(effectiveKey, jsonValueToJava(node.get("value")));
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                collectDefaultControlState(child, state);
            }
        }
    }

    private static Object jsonValueToJava(JsonNode val) {
        if (val == null || val.isNull()) {
            return null;
        }
        if (val.isBoolean()) {
            return val.asBoolean();
        }
        if (val.isInt()) {
            return val.asInt();
        }
        if (val.isLong()) {
            return val.asLong();
        }
        if (val.isNumber()) {
            return val.asDouble();
        }
        return val.asString();
    }

    private LlmException invalid(String reason) {
        return new LlmException(ErrorCode.INVALID_OUTPUT, reason);
    }

    private static final class ValidationState {
        int nodeCount = 0;
        final Set<String> usedIds = new HashSet<>();
    }
}
