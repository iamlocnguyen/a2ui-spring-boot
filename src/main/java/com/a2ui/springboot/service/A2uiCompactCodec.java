package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiPropSpec.PropType;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Bidirectional boundary codec between Compact Wire Protocol (v:1) and Canonical A2UI (version:"0.1").
 */
public class A2uiCompactCodec {

    public static final int COMPACT_VERSION = 1;
    public static final String LEGACY_VERSION = "0.1";

    public enum DocumentFormat {
        LEGACY_FULL,
        COMPACT_V1
    }

    private final A2uiCatalog catalog;
    private final ObjectMapper objectMapper;

    public A2uiCompactCodec(A2uiCatalog catalog, ObjectMapper objectMapper) {
        this.catalog = catalog;
        this.objectMapper = objectMapper;
    }

    public DocumentFormat detectFormat(JsonNode raw) {
        if (raw == null || !raw.isObject()) {
            throw invalid("A2UI payload must be a JSON object");
        }
        boolean hasV = raw.has("v");
        boolean hasVersion = raw.has("version");
        if (hasV && hasVersion) {
            throw invalid("A2UI payload cannot mix compact 'v' and legacy 'version'");
        }
        if (hasV) {
            if (raw.has("root") || raw.has("state")) {
                throw invalid("Compact A2UI payload cannot contain 'root' or 'state'");
            }
            JsonNode vNode = raw.get("v");
            if (vNode == null || (!vNode.isInt() && !vNode.isLong()) || vNode.asLong() != COMPACT_VERSION) {
                throw invalid("Unsupported compact A2UI version");
            }
            return DocumentFormat.COMPACT_V1;
        }
        if (raw.has("r") || raw.has("st")) {
            throw invalid("Legacy A2UI payload cannot contain compact 'r' or 'st'");
        }
        if (hasVersion) {
            JsonNode versionNode = raw.get("version");
            if (versionNode != null && !versionNode.isNull()) {
                if (!versionNode.isString() || !LEGACY_VERSION.equals(versionNode.asString())) {
                    throw invalid("Unsupported A2UI version");
                }
            }
            return DocumentFormat.LEGACY_FULL;
        }
        if (raw.has("root")) {
            return DocumentFormat.LEGACY_FULL;
        }
        throw invalid("A2UI payload must contain 'v' or 'root'");
    }

    public JsonNode toCanonical(JsonNode raw) {
        DocumentFormat format = detectFormat(raw);
        if (format == DocumentFormat.LEGACY_FULL) {
            rejectDangerousKeysDeep(raw, 1);
            return raw;
        }

        JsonNode compactRoot = raw.get("r");
        if (compactRoot == null || !compactRoot.isObject()) {
            throw invalid("Compact A2UI payload must contain an 'r' object");
        }

        DecodeState state = new DecodeState();
        ObjectNode canonicalRoot = decodeNode(compactRoot, 1, state);

        ObjectNode canonicalDoc = objectMapper.createObjectNode();
        canonicalDoc.put("version", LEGACY_VERSION);
        if (raw.has("st")) {
            rejectDangerousKeysDeep(raw.get("st"), 1);
            canonicalDoc.set("state", raw.get("st"));
        }
        canonicalDoc.set("root", canonicalRoot);
        return canonicalDoc;
    }

    public ObjectNode toCompact(JsonNode canonical) {
        if (canonical == null || !canonical.isObject()) {
            throw invalid("Canonical A2UI payload must be a JSON object");
        }
        JsonNode rootNode = canonical.get("root");
        if (rootNode == null || !rootNode.isObject()) {
            throw invalid("Canonical A2UI payload must contain a 'root' object");
        }
        ObjectNode compactDoc = objectMapper.createObjectNode();
        compactDoc.put("v", COMPACT_VERSION);
        JsonNode stateNode = canonical.get("state");
        if (stateNode != null && stateNode.isObject() && !stateNode.isEmpty()) {
            compactDoc.set("st", stateNode);
        }
        compactDoc.set("r", encodeNode(rootNode));
        return compactDoc;
    }

    public ObjectNode decodeCompactNode(JsonNode rawNode) {
        rejectDangerousKeysDeep(rawNode, 1);
        return decodeNode(rawNode, 1, new DecodeState());
    }

    public ObjectNode encodeCompactNode(JsonNode canonicalNode) {
        return encodeNode(canonicalNode);
    }

    public ObjectNode decodeCompactProps(A2uiComponentSpec spec, JsonNode rawProps) {
        if (rawProps == null || !rawProps.isObject()) {
            throw invalid("Patch 'props' must be an object");
        }
        rejectDangerousKeysDeep(rawProps, 1);
        Map<String, A2uiPropSpec> propByAlias = catalog.propAliasesFor(spec.name());
        Set<String> seenCanonicalProps = new HashSet<>();
        ObjectNode out = objectMapper.createObjectNode();
        for (Map.Entry<String, JsonNode> entry : rawProps.properties()) {
            String key = entry.getKey();
            if ("t".equals(key) || "type".equals(key) || "id".equals(key)
                    || "c".equals(key) || "children".equals(key)
                    || "v".equals(key) || "r".equals(key)
                    || "version".equals(key) || "root".equals(key)
                    || "st".equals(key) || "state".equals(key)) {
                throw invalid("Patch 'props' cannot modify structural key: " + key);
            }
            if (A2uiPropSpec.RESERVED_NAMES.contains(key)) {
                throw invalid("Forbidden property key: " + key);
            }
            A2uiPropSpec propSpec = propByAlias.get(key);
            if (propSpec == null) {
                A2uiPropSpec byFullName = spec.props().get(key);
                if (byFullName != null) {
                    if (byFullName.alias() != null) {
                        throw invalid("Use compact alias '" + byFullName.alias() + "' instead of '" + key + "'");
                    }
                    propSpec = byFullName;
                }
            }
            if (propSpec == null) {
                throw invalid("Unsupported property '" + key + "' on " + spec.name());
            }
            if (!seenCanonicalProps.add(propSpec.name())) {
                throw invalid("Duplicate property '" + propSpec.name() + "' in patch props");
            }
            out.set(propSpec.name(), decodePropValue(entry.getValue(), propSpec));
        }
        return out;
    }

    public ObjectNode encodeCompactProps(A2uiComponentSpec spec, JsonNode canonicalProps) {
        ObjectNode out = objectMapper.createObjectNode();
        if (canonicalProps == null || !canonicalProps.isObject()) {
            return out;
        }
        for (Map.Entry<String, JsonNode> entry : canonicalProps.properties()) {
            A2uiPropSpec propSpec = spec.props().get(entry.getKey());
            if (propSpec == null) {
                continue;
            }
            String key = propSpec.alias() != null ? propSpec.alias() : propSpec.name();
            out.set(key, encodePropValue(entry.getValue(), propSpec));
        }
        return out;
    }

    private ObjectNode decodeNode(JsonNode rawNode, int depth, DecodeState state) {
        if (depth > ChatConstraints.MAX_A2UI_DEPTH) {
            throw invalid("A2UI tree depth exceeds " + ChatConstraints.MAX_A2UI_DEPTH);
        }
        state.nodeCount++;
        if (state.nodeCount > ChatConstraints.MAX_A2UI_NODES) {
            throw invalid("A2UI node count exceeds " + ChatConstraints.MAX_A2UI_NODES);
        }
        if (rawNode == null || !rawNode.isObject()) {
            throw invalid("A2UI node must be an object");
        }
        if (rawNode.has("type") || rawNode.has("children") || rawNode.has("v") || rawNode.has("r")
                || rawNode.has("version") || rawNode.has("root") || rawNode.has("st") || rawNode.has("state")) {
            throw invalid("Compact A2UI node cannot use full structural keys or envelope keys");
        }

        JsonNode typeNode = rawNode.get("t");
        if (typeNode == null || !typeNode.isString() || typeNode.asString().isBlank()) {
            throw invalid("Field 't' must be a non-blank string");
        }
        String rawType = typeNode.asString();
        A2uiComponentSpec spec = resolveCompactComponent(rawType);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("type", spec.name());

        if (rawNode.has("id")) {
            out.set("id", rawNode.get("id"));
        }

        Map<String, A2uiPropSpec> propByAlias = catalog.propAliasesFor(spec.name());
        Set<String> seenCanonicalProps = new HashSet<>();

        for (Map.Entry<String, JsonNode> entry : rawNode.properties()) {
            String key = entry.getKey();
            if ("t".equals(key) || "id".equals(key) || "c".equals(key)) {
                continue;
            }
            if (A2uiPropSpec.RESERVED_NAMES.contains(key)) {
                throw invalid("Forbidden property key: " + key);
            }

            A2uiPropSpec propSpec = propByAlias.get(key);
            if (propSpec == null) {
                A2uiPropSpec byFullName = spec.props().get(key);
                if (byFullName != null) {
                    if (byFullName.alias() != null) {
                        throw invalid("Use compact alias '" + byFullName.alias() + "' instead of '" + key + "'");
                    }
                    propSpec = byFullName;
                }
            }

            if (propSpec == null) {
                continue;
            }
            if (!seenCanonicalProps.add(propSpec.name())) {
                throw invalid("Duplicate property '" + propSpec.name() + "' in compact node");
            }

            if (entry.getValue() != null && entry.getValue().isObject()) {
                rejectDangerousKeysDeep(entry.getValue(), 1);
            }
            JsonNode val = decodePropValue(entry.getValue(), propSpec);
            out.set(propSpec.name(), val);
        }

        if (rawNode.has("c")) {
            JsonNode childrenNode = rawNode.get("c");
            if (!childrenNode.isArray()) {
                throw invalid(spec.name() + " 'c' must be an array");
            }
            ArrayNode canonicalChildren = objectMapper.createArrayNode();
            for (JsonNode child : childrenNode) {
                canonicalChildren.add(decodeNode(child, depth + 1, state));
            }
            out.set("children", canonicalChildren);
        } else if (spec.childPolicy() == ChildPolicy.OPTIONAL) {
            out.set("children", objectMapper.createArrayNode());
        }

        return out;
    }

    private A2uiComponentSpec resolveCompactComponent(String rawType) {
        char first = rawType.charAt(0);
        if (first >= 'a' && first <= 'z') {
            A2uiComponentSpec spec = catalog.findByAlias(rawType);
            if (spec == null) {
                throw invalid("Unsupported compact component alias: " + rawType);
            }
            return spec;
        }
        A2uiComponentSpec spec = catalog.findByName(rawType);
        if (spec == null) {
            throw invalid("Unsupported primitive type: " + rawType);
        }
        if (spec.alias() != null) {
            throw invalid("Use compact alias '" + spec.alias() + "' instead of '" + spec.name() + "'");
        }
        return spec;
    }

    private JsonNode decodePropValue(JsonNode rawVal, A2uiPropSpec propSpec) {
        if (propSpec.type() != PropType.ENUM || propSpec.enumAliases().isEmpty()
                || rawVal == null || !rawVal.isString()) {
            return rawVal;
        }
        String rawStr = rawVal.asString();
        String fullVal = propSpec.reverseEnumAliases().get(rawStr);
        if (fullVal != null) {
            return objectMapper.getNodeFactory().stringNode(fullVal);
        }
        if (propSpec.enumAliases().containsKey(rawStr)) {
            throw invalid("Use compact enum alias '" + propSpec.enumAliases().get(rawStr)
                    + "' instead of '" + rawStr + "' for '" + propSpec.name() + "'");
        }
        return rawVal;
    }

    private ObjectNode encodeNode(JsonNode canonicalNode) {
        String type = canonicalNode.path("type").asString("");
        A2uiComponentSpec spec = catalog.require(type);

        ObjectNode out = objectMapper.createObjectNode();
        out.put("t", spec.alias() != null ? spec.alias() : spec.name());

        if (canonicalNode.has("id") && !canonicalNode.get("id").isNull()) {
            out.set("id", canonicalNode.get("id"));
        }

        for (A2uiPropSpec propSpec : spec.props().values()) {
            JsonNode val = canonicalNode.get(propSpec.name());
            if (val == null || val.isNull()) {
                continue;
            }
            if (!propSpec.required() && isDefaultValue(val, propSpec.defaultValue())) {
                continue;
            }
            String key = propSpec.alias() != null ? propSpec.alias() : propSpec.name();
            JsonNode encodedVal = encodePropValue(val, propSpec);
            out.set(key, encodedVal);
        }

        if (spec.childPolicy() != ChildPolicy.NONE) {
            JsonNode childrenNode = canonicalNode.get("children");
            ArrayNode compactChildren = objectMapper.createArrayNode();
            if (childrenNode != null && childrenNode.isArray()) {
                for (JsonNode child : childrenNode) {
                    compactChildren.add(encodeNode(child));
                }
            }
            if (spec.childPolicy() == ChildPolicy.REQUIRED || !compactChildren.isEmpty()) {
                out.set("c", compactChildren);
            }
        }

        return out;
    }

    private JsonNode encodePropValue(JsonNode val, A2uiPropSpec propSpec) {
        if (propSpec.type() != PropType.ENUM || propSpec.enumAliases().isEmpty() || !val.isString()) {
            return val;
        }
        String alias = propSpec.enumAliases().get(val.asString());
        if (alias != null) {
            return objectMapper.getNodeFactory().stringNode(alias);
        }
        return val;
    }

    private static boolean isDefaultValue(JsonNode val, Object defaultValue) {
        if (defaultValue == null) {
            return false;
        }
        if (defaultValue instanceof Boolean b) {
            return val.isBoolean() && val.asBoolean() == b;
        }
        if (defaultValue instanceof Integer i) {
            return (val.isInt() || val.isLong()) && val.asLong() == i.longValue();
        }
        if (defaultValue instanceof String s) {
            return val.isString() && s.equals(val.asString());
        }
        return false;
    }

    public static void rejectDangerousKeysDeep(JsonNode node, int depth) {
        if (node == null || depth > ChatConstraints.MAX_A2UI_DEPTH + 4) {
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String k = entry.getKey();
                if (A2uiPropSpec.RESERVED_NAMES.contains(k) && ("__proto__".equals(k) || "constructor".equals(k)
                        || "prototype".equals(k) || "toString".equals(k) || "valueOf".equals(k)
                        || "hasOwnProperty".equals(k) || "isPrototypeOf".equals(k)
                        || "toLocaleString".equals(k) || "propertyIsEnumerable".equals(k))) {
                    throw invalid("Forbidden property key: " + k);
                }
                rejectDangerousKeysDeep(entry.getValue(), depth + 1);
            }
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                rejectDangerousKeysDeep(item, depth + 1);
            }
        }
    }

    private static LlmException invalid(String reason) {
        return new LlmException(ErrorCode.INVALID_OUTPUT, reason);
    }

    private static final class DecodeState {
        int nodeCount = 0;
    }
}
