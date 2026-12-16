package com.a2ui.springboot.service;

import com.a2ui.springboot.exception.InvalidInputException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Pure iterative projection converting canonical flat adjacency-map {@code chat_ui} JSON
 * ({@code { v, root, nodes }}) into a nested, React Native-ready {@code reactTree} JSON structure.
 *
 * <p>Uses explicit {@link ArrayDeque} traversal (zero recursion) and strict allowlists for
 * component mapping, props, cross-platform Expo Web/Mobile styles, and image URIs so untrusted LLM
 * output can never inject event handler strings, unsafe URI schemes, or unsupported style values.
 * Does not mutate or replace the canonical flat {@code ui} stored in PostgreSQL.
 */
@Component
public class ReactUiConverter {

    /** Independent schema version for the React Native {@code reactTree} response contract. */
    public static final int REACT_TREE_SCHEMA_VERSION = 1;

    private static final JsonNodeFactory NODE_FACTORY = JsonNodeFactory.instance;

    private static final Map<String, String> TYPE_TO_COMPONENT = Map.of(
            "column", "View",
            "row", "View",
            "card", "View",
            "list", "View",
            "text", "Text",
            "textInput", "TextInput",
            "button", "Pressable",
            "switch", "Switch",
            "select", "Select",
            "image", "Image");

    private static final Set<String> NUMERIC_STYLE_KEYS = Set.of(
            "flex", "gap",
            "padding", "paddingHorizontal", "paddingVertical",
            "paddingTop", "paddingBottom", "paddingLeft", "paddingRight",
            "margin", "marginHorizontal", "marginVertical",
            "marginTop", "marginBottom", "marginLeft", "marginRight",
            "width", "height", "minWidth", "maxWidth", "minHeight", "maxHeight",
            "borderWidth", "borderRadius", "fontSize", "lineHeight");

    private static final Set<String> PERCENT_ALLOWED_STYLE_KEYS = Set.of(
            "width", "height", "minWidth", "maxWidth", "minHeight", "maxHeight");

    private static final Set<String> COLOR_STYLE_KEYS = Set.of(
            "backgroundColor", "borderColor", "color");

    private static final Map<String, Set<String>> ENUM_STYLE_VALUES = Map.of(
            "flexDirection", Set.of("row", "column", "row-reverse", "column-reverse"),
            "alignItems", Set.of("flex-start", "flex-end", "center", "stretch", "baseline"),
            "justifyContent", Set.of("flex-start", "flex-end", "center", "space-between", "space-around", "space-evenly"),
            "flexWrap", Set.of("wrap", "nowrap"),
            "fontWeight", Set.of("normal", "bold", "100", "200", "300", "400", "500", "600", "700", "800", "900"),
            "textAlign", Set.of("auto", "left", "right", "center", "justify"));

    private static final Set<String> ALLOWED_KEYBOARD_TYPES = Set.of(
            "default", "email-address", "numeric", "phone-pad", "number-pad", "decimal-pad", "url");

    private static final Set<String> ALLOWED_RESIZE_MODES = Set.of(
            "cover", "contain", "stretch", "center");

    private static final Set<String> ALLOWED_VARIANTS = Set.of(
            "primary", "secondary", "outline", "danger", "title", "subtitle", "caption", "body", "default");

    private static final Set<String> FORBIDDEN_BIND_SEGMENTS = Set.of(
            "__proto__", "constructor", "prototype");

    private static final Pattern PERCENT_PATTERN = Pattern.compile("^\\d{1,3}(\\.\\d{1,2})?%$");
    private static final Pattern SAFE_COLOR_PATTERN = Pattern.compile(
            "^(#[0-9a-fA-F]{3,8}|[a-zA-Z]{3,20}|rgba?\\(\\s*\\d{1,3}\\s*,\\s*\\d{1,3}\\s*,\\s*\\d{1,3}(\\s*,\\s*(0|1|0?\\.\\d+))?\\s*\\))$");

    private record PendingNode(String id, ObjectNode element) {
    }

    /**
     * Sanitized mutable fields ({@code props}, {@code bind}, {@code action}) for an updated node
     * projected from a canonical flat node.
     *
     * @param props sanitized props object (always non-null, containing at least {@code style} for row/column)
     * @param bind safe bind path, or {@code null} if absent/unsafe
     * @param action sanitized action object, or {@code null} if absent/invalid
     */
    public record SanitizedNodeFields(ObjectNode props, String bind, ObjectNode action) {
    }

    /**
     * Converts a validated canonical flat {@code ui} JSON object into a nested React Native
     * {@code reactTree} JSON object ({@code { schemaVersion: 1, root: ... }}).
     *
     * @param canonicalUi canonical flat UI JSON ({@code v}, {@code root}, {@code nodes})
     * @return nested React-ready JSON tree with sanitized props, styles, and guaranteed array {@code children}
     * @throws InvalidInputException if the input is structurally malformed or contains a cycle
     */
    public ObjectNode toReactTree(JsonNode canonicalUi) {
        if (canonicalUi == null || !canonicalUi.isObject()) {
            throw new InvalidInputException("Nội dung ui không hợp lệ để chuyển sang reactTree");
        }
        JsonNode rootIdNode = canonicalUi.get("root");
        JsonNode nodes = canonicalUi.get("nodes");
        if (rootIdNode == null || !rootIdNode.isString() || nodes == null || !nodes.isObject()) {
            throw new InvalidInputException("Thiếu ui.root hoặc ui.nodes khi chuyển sang reactTree");
        }

        ObjectNode rootElement = toReactSubtree(nodes, rootIdNode.asString());
        ObjectNode wrapper = NODE_FACTORY.objectNode();
        wrapper.put("schemaVersion", REACT_TREE_SCHEMA_VERSION);
        wrapper.set("root", rootElement);
        return wrapper;
    }

    /**
     * Converts a validated subtree rooted at {@code subtreeRootId} within a canonical flat
     * {@code nodes} map into a nested React Native {@code ReactUiNode} tree.
     *
     * @param nodes flat node map from canonical {@code ui.nodes}
     * @param subtreeRootId identifier of the subtree root node
     * @return nested {@code ReactUiNode} JSON object with sanitized props, styles, and array {@code children}
     * @throws InvalidInputException if the root or any child node is missing, malformed, or cyclic
     */
    public ObjectNode toReactSubtree(JsonNode nodes, String subtreeRootId) {
        if (nodes == null || !nodes.isObject() || subtreeRootId == null || subtreeRootId.isBlank()) {
            throw new InvalidInputException("Thiếu dữ liệu node khi chuyển sang reactTree");
        }
        JsonNode flatRoot = nodes.get(subtreeRootId);
        if (flatRoot == null || !flatRoot.isObject()) {
            throw new InvalidInputException("Node gốc " + subtreeRootId + " không tồn tại trong ui.nodes");
        }

        Set<String> visited = new HashSet<>();
        visited.add(subtreeRootId);

        ObjectNode rootElement = buildShellNode(subtreeRootId, flatRoot);
        Deque<PendingNode> stack = new ArrayDeque<>();
        stack.push(new PendingNode(subtreeRootId, rootElement));

        while (!stack.isEmpty()) {
            PendingNode current = stack.pop();
            JsonNode flatCurrent = nodes.get(current.id());
            JsonNode childrenIds = flatCurrent.get("children");
            if (childrenIds == null || !childrenIds.isArray() || childrenIds.isEmpty()) {
                continue;
            }

            ArrayNode childrenOut = (ArrayNode) current.element().get("children");
            List<PendingNode> nextBatch = new ArrayList<>(childrenIds.size());
            for (JsonNode childIdNode : childrenIds) {
                if (childIdNode == null || !childIdNode.isString()) {
                    throw new InvalidInputException("ID node con không hợp lệ khi chuyển sang reactTree");
                }
                String childId = childIdNode.asString();
                if (!visited.add(childId)) {
                    throw new InvalidInputException("Phát hiện chu trình hoặc node trùng cha khi chuyển sang reactTree");
                }
                JsonNode flatChild = nodes.get(childId);
                if (flatChild == null || !flatChild.isObject()) {
                    throw new InvalidInputException("Node con không tồn tại trong ui.nodes");
                }
                ObjectNode childElement = buildShellNode(childId, flatChild);
                childrenOut.add(childElement);
                nextBatch.add(new PendingNode(childId, childElement));
            }
            // Push children in reverse order so LIFO stack traversal preserves original child order.
            for (int i = nextBatch.size() - 1; i >= 0; i--) {
                stack.push(nextBatch.get(i));
            }
        }

        return rootElement;
    }

    /**
     * Extracts and sanitizes the mutable fields ({@code props}, {@code bind}, {@code action}) of a
     * canonical flat node after an incremental {@code upd} patch.
     *
     * @param flatNode canonical flat node object
     * @return sanitized {@link SanitizedNodeFields}
     */
    public SanitizedNodeFields sanitizeNodeFields(JsonNode flatNode) {
        if (flatNode == null || !flatNode.isObject()) {
            throw new InvalidInputException("Node cập nhật không hợp lệ");
        }
        JsonNode typeNode = flatNode.get("type");
        if (typeNode == null || !typeNode.isString()) {
            throw new InvalidInputException("Node thiếu trường type hợp lệ");
        }
        String type = typeNode.asString();
        if (!TYPE_TO_COMPONENT.containsKey(type)) {
            throw new InvalidInputException("Loại component không được hỗ trợ trong reactTree: " + type);
        }
        ObjectNode props = sanitizeProps(type, flatNode.get("props"));
        String bind = null;
        JsonNode bindNode = flatNode.get("bind");
        if (bindNode != null && bindNode.isString() && isSafeBindPath(bindNode.asString())) {
            bind = bindNode.asString();
        }
        ObjectNode action = null;
        JsonNode actionNode = flatNode.get("action");
        if (actionNode != null && actionNode.isObject()) {
            action = sanitizeAction(actionNode);
        }
        return new SanitizedNodeFields(props, bind, action);
    }

    private ObjectNode buildShellNode(String id, JsonNode flatNode) {
        JsonNode typeNode = flatNode.get("type");
        if (typeNode == null || !typeNode.isString()) {
            throw new InvalidInputException("Node thiếu trường type hợp lệ");
        }
        String type = typeNode.asString();
        String component = TYPE_TO_COMPONENT.get(type);
        if (component == null) {
            throw new InvalidInputException("Loại component không được hỗ trợ trong reactTree: " + type);
        }

        ObjectNode element = NODE_FACTORY.objectNode();
        element.put("id", id);
        element.put("type", type);
        element.put("component", component);
        element.set("props", sanitizeProps(type, flatNode.get("props")));

        JsonNode bindNode = flatNode.get("bind");
        if (bindNode != null && bindNode.isString()) {
            String bindPath = bindNode.asString();
            if (isSafeBindPath(bindPath)) {
                element.put("bind", bindPath);
            }
        }

        JsonNode actionNode = flatNode.get("action");
        if (actionNode != null && actionNode.isObject()) {
            ObjectNode sanitizedAction = sanitizeAction(actionNode);
            if (sanitizedAction != null) {
                element.set("action", sanitizedAction);
            }
        }

        // Guarantee children is always an array even for leaf components.
        element.set("children", NODE_FACTORY.arrayNode());
        return element;
    }

    private ObjectNode sanitizeProps(String type, JsonNode rawProps) {
        ObjectNode out = NODE_FACTORY.objectNode();
        ObjectNode source = (rawProps != null && rawProps.isObject()) ? (ObjectNode) rawProps : null;

        ObjectNode sanitizedStyle = sanitizeStyle(source != null ? source.get("style") : null);
        // Ensure column/row layout direction is explicit for React Native View consumers.
        if ("column".equals(type) && !sanitizedStyle.has("flexDirection")) {
            sanitizedStyle.put("flexDirection", "column");
        } else if ("row".equals(type) && !sanitizedStyle.has("flexDirection")) {
            sanitizedStyle.put("flexDirection", "row");
        }
        if (!sanitizedStyle.isEmpty()) {
            out.set("style", sanitizedStyle);
        }

        if (source == null) {
            if ("select".equals(type)) {
                out.set("options", NODE_FACTORY.arrayNode());
            }
            return out;
        }

        switch (type) {
            case "column", "row", "list" -> {
                // Layout containers only expose sanitized style.
            }
            case "card" -> {
                copyStringIfPresent(source, out, "title", "title");
                copyAllowedVariant(source, out);
            }
            case "text" -> {
                String textValue = firstString(source, "text", "content", "label", "value");
                if (textValue != null) {
                    out.put("text", textValue);
                }
                copyPositiveIntIfPresent(source, out, "numberOfLines");
                copyAllowedVariant(source, out);
            }
            case "textInput" -> {
                copyStringIfPresent(source, out, "label", "label");
                copyStringIfPresent(source, out, "placeholder", "placeholder");
                copyBooleanIfPresent(source, out, "multiline");
                copyBooleanIfPresent(source, out, "secureTextEntry");
                copyBooleanIfPresent(source, out, "editable");
                copyPositiveIntIfPresent(source, out, "maxLength");
                JsonNode kb = source.get("keyboardType");
                if (kb != null && kb.isString() && ALLOWED_KEYBOARD_TYPES.contains(kb.asString())) {
                    out.put("keyboardType", kb.asString());
                }
            }
            case "button" -> {
                String label = firstString(source, "label", "title", "text");
                if (label != null) {
                    out.put("label", label);
                }
                copyBooleanIfPresent(source, out, "disabled");
                copyAllowedVariant(source, out);
            }
            case "switch" -> {
                copyStringIfPresent(source, out, "label", "label");
                copyBooleanIfPresent(source, out, "disabled");
            }
            case "select" -> {
                copyStringIfPresent(source, out, "label", "label");
                copyStringIfPresent(source, out, "placeholder", "placeholder");
                copyBooleanIfPresent(source, out, "disabled");
                out.set("options", sanitizeSelectOptions(source.get("options")));
            }
            case "image" -> {
                String rawUri = firstString(source, "uri", "src", "url");
                if (rawUri != null && isSafeImageUri(rawUri)) {
                    out.put("uri", rawUri.trim());
                }
                copyStringIfPresent(source, out, "alt", "alt");
                JsonNode resizeMode = source.get("resizeMode");
                if (resizeMode != null && resizeMode.isString()
                        && ALLOWED_RESIZE_MODES.contains(resizeMode.asString())) {
                    out.put("resizeMode", resizeMode.asString());
                }
            }
            default -> {
                // Unreachable because TYPE_TO_COMPONENT already guards allowed types.
            }
        }
        return out;
    }

    private ObjectNode sanitizeStyle(JsonNode rawStyle) {
        ObjectNode out = NODE_FACTORY.objectNode();
        if (rawStyle == null || !rawStyle.isObject()) {
            return out;
        }
        for (Map.Entry<String, JsonNode> entry : rawStyle.properties()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                continue;
            }
            if ("opacity".equals(key)) {
                if (value.isNumber()) {
                    double num = value.asDouble();
                    if (Double.isFinite(num)) {
                        double clamped = Math.max(0.0, Math.min(1.0, num));
                        out.put("opacity", clamped);
                    }
                }
                continue;
            }
            if (NUMERIC_STYLE_KEYS.contains(key)) {
                if (value.isNumber()) {
                    double num = value.asDouble();
                    if (Double.isFinite(num)) {
                        if (value.isIntegralNumber()) {
                            out.put(key, value.asLong());
                        } else {
                            out.put(key, num);
                        }
                    }
                } else if (value.isString() && PERCENT_ALLOWED_STYLE_KEYS.contains(key)
                        && PERCENT_PATTERN.matcher(value.asString().trim()).matches()) {
                    out.put(key, value.asString().trim());
                }
                continue;
            }
            if (COLOR_STYLE_KEYS.contains(key)) {
                if (value.isString()) {
                    String color = value.asString().trim();
                    if (SAFE_COLOR_PATTERN.matcher(color).matches()) {
                        out.put(key, color);
                    }
                }
                continue;
            }
            Set<String> allowedEnums = ENUM_STYLE_VALUES.get(key);
            if (allowedEnums != null) {
                String enumVal = value.isString()
                        ? value.asString().trim()
                        : (value.isIntegralNumber() ? String.valueOf(value.asLong()) : null);
                if (enumVal != null && allowedEnums.contains(enumVal)) {
                    out.put(key, enumVal);
                }
            }
        }
        return out;
    }

    private ArrayNode sanitizeSelectOptions(JsonNode rawOptions) {
        ArrayNode out = NODE_FACTORY.arrayNode();
        if (rawOptions == null || !rawOptions.isArray()) {
            return out;
        }
        for (JsonNode item : rawOptions) {
            if (item == null || item.isNull()) {
                continue;
            }
            if (item.isString() || item.isNumber() || item.isBoolean()) {
                String text = item.asString();
                ObjectNode opt = NODE_FACTORY.objectNode();
                opt.put("label", text);
                opt.put("value", text);
                out.add(opt);
            } else if (item.isObject()) {
                String val = firstString(item, "value", "id", "label");
                String lbl = firstString(item, "label", "text", "value");
                if (val != null && lbl != null) {
                    ObjectNode opt = NODE_FACTORY.objectNode();
                    opt.put("label", lbl);
                    opt.put("value", val);
                    out.add(opt);
                }
            }
        }
        return out;
    }

    private ObjectNode sanitizeAction(JsonNode rawAction) {
        JsonNode nameNode = rawAction.get("name");
        if (nameNode == null || !nameNode.isString() || nameNode.asString().isBlank()) {
            return null;
        }
        ObjectNode out = NODE_FACTORY.objectNode();
        out.put("name", nameNode.asString().trim());
        JsonNode payload = rawAction.get("payload");
        if (payload != null && !payload.isNull()) {
            out.set("payload", payload.deepCopy());
        }
        return out;
    }

    private static boolean isSafeBindPath(String bindPath) {
        if (bindPath == null || !UiValidator.BIND_PATH_PATTERN.matcher(bindPath).matches()) {
            return false;
        }
        for (String segment : bindPath.split("\\.")) {
            if (FORBIDDEN_BIND_SEGMENTS.contains(segment)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Allows only well-formed {@code https://} or {@code http://} image URIs with a host and no
     * embedded userinfo credentials, blocking {@code javascript:}, {@code data:}, {@code file:},
     * and {@code content:} schemes.
     */
    private static boolean isSafeImageUri(String rawUri) {
        String trimmed = rawUri.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        try {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            String lower = scheme.toLowerCase(Locale.ROOT);
            if (!"https".equals(lower) && !"http".equals(lower)) {
                return false;
            }
            return uri.getHost() != null && !uri.getHost().isBlank() && uri.getUserInfo() == null;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String firstString(JsonNode source, String... keys) {
        for (String key : keys) {
            JsonNode node = source.get(key);
            if (node != null && node.isString()) {
                return node.asString();
            }
        }
        return null;
    }

    private static void copyStringIfPresent(JsonNode source, ObjectNode out, String fromKey, String toKey) {
        JsonNode node = source.get(fromKey);
        if (node != null && node.isString()) {
            out.put(toKey, node.asString());
        }
    }

    private static void copyBooleanIfPresent(JsonNode source, ObjectNode out, String key) {
        JsonNode node = source.get(key);
        if (node != null && node.isBoolean()) {
            out.put(key, node.asBoolean());
        }
    }

    private static void copyPositiveIntIfPresent(JsonNode source, ObjectNode out, String key) {
        JsonNode node = source.get(key);
        if (node != null && node.isIntegralNumber()) {
            int val = node.asInt();
            if (val > 0) {
                out.put(key, val);
            }
        }
    }

    private static void copyAllowedVariant(JsonNode source, ObjectNode out) {
        JsonNode variant = source.get("variant");
        if (variant != null && variant.isString()) {
            String normalized = variant.asString().trim().toLowerCase(Locale.ROOT);
            if (ALLOWED_VARIANTS.contains(normalized)) {
                out.put("variant", normalized);
            }
        }
    }
}
