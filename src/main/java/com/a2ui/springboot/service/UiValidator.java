package com.a2ui.springboot.service;

import com.a2ui.springboot.exception.InvalidInputException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Pure structural validator for {@code chat_ui} flat adjacency-map trees and {@code chat_state}
 * JSON objects.
 *
 * <p>Uses explicit {@link ArrayDeque} traversals (no recursion) to verify schema version, allowed
 * component types, absence of cycles/multi-parent edges, absence of orphan nodes, and absence of
 * NUL bytes ({@code \u0000}) rejected by PostgreSQL.
 */
@Component
public class UiValidator {

    /** Current supported schema version stored at {@code ui.v}. */
    public static final int SUPPORTED_UI_VERSION = 1;

    /** Valid node identifier format: starts with ASCII letter, followed by [A-Za-z0-9_-]. */
    public static final Pattern NODE_ID_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_-]*$");

    /** Valid dot-separated state binding path (e.g. {@code form.customerName}). */
    public static final Pattern BIND_PATH_PATTERN =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*$");

    /** Closed whitelist of allowed component types rendered by the client. */
    public static final Set<String> ALLOWED_TYPES = Set.of(
            "column",
            "row",
            "card",
            "text",
            "textInput",
            "button",
            "switch",
            "select",
            "list",
            "image");

    /** Subset of {@link #ALLOWED_TYPES} permitted to contain child nodes. */
    public static final Set<String> CONTAINER_TYPES = Set.of("column", "row", "card", "list");

    /**
     * Validates a complete {@code chat_ui} JSON payload against schema, whitelist, and graph rules.
     *
     * @param ui root JSON node of the UI contract ({@code v}, {@code root}, {@code nodes})
     * @throws InvalidInputException if any structural, type, cycle, orphan, or NUL rule fails
     */
    public void validateUi(JsonNode ui) {
        require(ui != null && ui.isObject(), "Nội dung ui phải là JSON object");

        JsonNode versionNode = ui.get("v");
        require(versionNode != null && versionNode.isInt()
                && versionNode.asInt() == SUPPORTED_UI_VERSION,
                "Phiên bản schema ui.v không hợp lệ (hỗ trợ v=" + SUPPORTED_UI_VERSION + ")");

        JsonNode rootNode = ui.get("root");
        require(rootNode != null && rootNode.isString(), "Trường ui.root phải là chuỗi hợp lệ");
        String rootId = rootNode.asString();
        require(isValidNodeId(rootId), "Định dạng ui.root không hợp lệ");

        JsonNode nodes = ui.get("nodes");
        require(nodes != null && nodes.isObject() && !nodes.isEmpty(),
                "Trường ui.nodes phải là JSON object không rỗng");
        require(nodes.has(rootId), "Node gốc ui.root không tồn tại trong ui.nodes");

        for (String key : nodes.propertyNames()) {
            require(isValidNodeId(key), "Định dạng node ID không hợp lệ");
        }

        // Iterative DFS from root checks cycles, multi-parent references, and orphan nodes.
        Set<String> visited = new HashSet<>(nodes.size());
        Deque<String> stack = new ArrayDeque<>();
        stack.push(rootId);

        while (!stack.isEmpty()) {
            String currentId = stack.pop();
            require(visited.add(currentId),
                    "Phát hiện chu trình hoặc node có nhiều hơn một cha trong cây giao diện");

            JsonNode node = nodes.get(currentId);
            require(node != null && node.isObject(), "Tham chiếu tới node không tồn tại hoặc sai định dạng");

            String type = validateNodeFields(node);
            JsonNode children = node.get("children");
            if (children != null && !children.isNull()) {
                require(children.isArray(), "Trường children phải là mảng ID");
                if (!children.isEmpty()) {
                    require(CONTAINER_TYPES.contains(type),
                            "Component không phải container không được chứa children");
                }
                for (JsonNode child : children) {
                    require(child != null && child.isString(), "Phần tử trong children phải là chuỗi node ID");
                    String childId = child.asString();
                    require(isValidNodeId(childId), "Định dạng child node ID không hợp lệ");
                    require(nodes.has(childId), "Tham chiếu tới child node không tồn tại trong ui.nodes");
                    stack.push(childId);
                }
            }
        }

        require(visited.size() == nodes.size(), "Phát hiện node mồ côi không kết nối từ ui.root");
    }

    /**
     * Validates a {@code chat_state} JSON object or RFC 7386 merge patch object.
     *
     * @param state JSON node representing state data or a state merge patch
     * @throws InvalidInputException if not a JSON object or containing NUL bytes
     */
    public void validateStateObject(JsonNode state) {
        require(state != null && state.isObject(), "Nội dung state phải là JSON object");
        validateNoNul(state);
    }

    /**
     * Iteratively scans a JSON subtree to reject NUL bytes ({@code \u0000}) in any key or string
     * value without risking stack overflow on deeply nested JSON.
     *
     * @param root JSON node to inspect
     * @throws InvalidInputException if any key or string contains {@code \u0000}
     */
    public void validateNoNul(JsonNode root) {
        if (root == null || root.isNull()) {
            return;
        }
        Deque<JsonNode> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            JsonNode current = stack.pop();
            if (current.isString()) {
                requireNoNul(current.asString());
            } else if (current.isObject()) {
                for (Map.Entry<String, JsonNode> entry : current.properties()) {
                    requireNoNul(entry.getKey());
                    if (entry.getValue() != null && !entry.getValue().isNull()) {
                        stack.push(entry.getValue());
                    }
                }
            } else if (current.isArray()) {
                for (JsonNode element : current) {
                    if (element != null && !element.isNull()) {
                        stack.push(element);
                    }
                }
            }
        }
    }

    /**
     * Checks whether a candidate node identifier matches {@link #NODE_ID_PATTERN}.
     *
     * @param id candidate node identifier
     * @return {@code true} if valid
     */
    public boolean isValidNodeId(String id) {
        return id != null && NODE_ID_PATTERN.matcher(id).matches();
    }

    private String validateNodeFields(JsonNode node) {
        JsonNode typeNode = node.get("type");
        require(typeNode != null && typeNode.isString(), "Mỗi node phải có trường type dạng chuỗi");
        String type = typeNode.asString();
        require(ALLOWED_TYPES.contains(type), "Loại component không nằm trong danh sách cho phép");

        JsonNode props = node.get("props");
        if (props != null && !props.isNull()) {
            require(props.isObject(), "Trường props phải là JSON object");
            validateNoNul(props);
        }

        JsonNode bind = node.get("bind");
        if (bind != null && !bind.isNull()) {
            require(bind.isString() && BIND_PATH_PATTERN.matcher(bind.asString()).matches(),
                    "Đường dẫn bind không hợp lệ");
        }

        JsonNode action = node.get("action");
        if (action != null && !action.isNull()) {
            require(action.isObject(), "Trường action phải là JSON object");
            JsonNode nameNode = action.get("name");
            require(nameNode != null && nameNode.isString() && !nameNode.asString().isBlank(),
                    "Trường action.name không được để trống");
            validateNoNul(action);
        }

        return type;
    }

    private static void requireNoNul(String value) {
        if (value != null && value.indexOf('\u0000') >= 0) {
            throw new InvalidInputException("Dữ liệu JSON chứa ký tự điều khiển không hợp lệ");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new InvalidInputException(message);
        }
    }
}
