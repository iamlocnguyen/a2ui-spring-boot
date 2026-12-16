package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.UiPatchPayload.ReactUiPatchOp;
import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.service.ReactUiConverter.SanitizedNodeFields;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Atomic patch engine for {@code chat_ui} (flat adjacency-map node operations) and
 * {@code chat_state} (RFC 7386 JSON Merge Patch).
 *
 * <p>Applies mutations sequentially on a deep copy in memory, projects each step into a sanitized
 * {@link ReactUiPatchOp} for incremental client tree merging, and validates the final graph with
 * {@link UiValidator} and {@link UserDbService} before returning.
 */
@Component
@RequiredArgsConstructor
public class UiPatcher {

    private final UiValidator uiValidator;
    private final ReactUiConverter reactUiConverter;
    private final UserDbService userDbService;
    private final JsonMapper jsonMapper;

    /**
     * Canonical decoded patch operation produced by {@link A2uiYamlCodec}.
     *
     * @param op operation kind ({@code add}, {@code upd}, {@code del}, {@code mov})
     * @param parentId target container node ID (for {@code add} and {@code mov})
     * @param index optional 0-based insertion index inside {@code parentId.children}
     * @param targetId existing node ID targeted by {@code upd}, {@code del}, or {@code mov}
     * @param addedRootId root node ID of the added node or subtree (for {@code add})
     * @param addedNodes canonical nodes keyed by ID to insert (for {@code add})
     * @param props partial props object to merge (for {@code upd}; {@code style} merges 1 level deep)
     * @param bindPresent {@code true} when {@code upd} explicitly touched {@code bind}
     * @param bind new bind path, or {@code null} to remove {@code bind}
     * @param actionPresent {@code true} when {@code upd} explicitly touched {@code action}
     * @param action new canonical action object, or {@code null} to remove {@code action}
     */
    public record UiPatchOp(
            String op,
            String parentId,
            Integer index,
            String targetId,
            String addedRootId,
            Map<String, ObjectNode> addedNodes,
            ObjectNode props,
            boolean bindPresent,
            String bind,
            boolean actionPresent,
            ObjectNode action) {
    }

    /**
     * Result of applying UI patch operations: the validated canonical UI snapshot and its matching
     * sanitized React patch operations.
     *
     * @param updatedUi complete validated canonical {@code chat_ui} JSON ({@code v}, {@code root}, {@code nodes})
     * @param reactOps ordered sanitized React patch operations for client merging
     */
    public record UiPatchResult(
            ObjectNode updatedUi,
            List<ReactUiPatchOp> reactOps) {
    }

    /**
     * Applies an ordered list of UI patch operations onto a deep copy of {@code currentUi},
     * projects each step for React Native, and validates the resulting graph atomically.
     *
     * @param currentUi existing validated canonical UI JSON ({@code v}, {@code root}, {@code nodes})
     * @param ops non-empty list of patch operations
     * @return {@link UiPatchResult} holding the updated canonical UI and sanitized client ops
     * @throws InvalidInputException if any operation is invalid or produces an invalid graph
     */
    public UiPatchResult applyUiOps(JsonNode currentUi, List<UiPatchOp> ops) {
        if (currentUi == null || !currentUi.isObject()) {
            throw new InvalidInputException("Không có giao diện hiện tại để áp dụng patch");
        }
        if (ops == null || ops.isEmpty()) {
            throw new InvalidInputException("Danh sách thao tác ops không được để trống");
        }

        ObjectNode working = (ObjectNode) currentUi.deepCopy();
        String rootId = working.path("root").asString("");
        JsonNode nodesRaw = working.get("nodes");
        if (rootId.isBlank() || !(nodesRaw instanceof ObjectNode nodes)) {
            throw new InvalidInputException("Cấu trúc giao diện hiện tại không hợp lệ");
        }

        List<ReactUiPatchOp> reactOps = new ArrayList<>(ops.size());
        for (UiPatchOp op : ops) {
            if (op == null || op.op() == null || op.op().isBlank()) {
                throw new InvalidInputException("Thao tác op không được để trống");
            }
            ReactUiPatchOp projected = switch (op.op().trim()) {
                case "add" -> applyAdd(nodes, op);
                case "upd" -> applyUpdate(nodes, op);
                case "del" -> applyRemove(nodes, rootId, op);
                case "mov" -> applyMove(nodes, rootId, op);
                default -> throw new InvalidInputException("Thao tác op không được hỗ trợ: " + op.op());
            };
            reactOps.add(projected);
        }

        uiValidator.validateUi(working);
        userDbService.validateDeclaredDbActionsInUi(working);
        return new UiPatchResult(working, List.copyOf(reactOps));
    }

    /**
     * Applies an RFC 7386 JSON Merge Patch onto a deep copy of {@code currentState}.
     *
     * <p>Object fields merge recursively; explicit {@code null} values delete keys; arrays and
     * primitives replace existing values wholesale.
     *
     * @param currentState existing state JSON object (nullable)
     * @param patch validated JSON Merge Patch object
     * @return new validated full state JSON object
     * @throws InvalidInputException if {@code patch} is invalid or contains NUL bytes
     */
    public ObjectNode applyStateMergePatch(JsonNode currentState, JsonNode patch) {
        uiValidator.validateStateObject(patch);
        ObjectNode working = (currentState instanceof ObjectNode obj)
                ? obj.deepCopy()
                : jsonMapper.createObjectNode();
        mergeObjects(working, (ObjectNode) patch);
        uiValidator.validateStateObject(working);
        return working;
    }

    private ReactUiPatchOp applyAdd(ObjectNode nodes, UiPatchOp op) {
        String parentId = requireNodeId(op.parentId(), "par");
        ObjectNode parent = requireContainerNode(nodes, parentId);
        String addedRootId = requireNodeId(op.addedRootId(), "id/r");
        Map<String, ObjectNode> addedNodes = op.addedNodes();
        if (addedNodes == null || addedNodes.isEmpty() || !addedNodes.containsKey(addedRootId)) {
            throw new InvalidInputException("Thao tác add thiếu node cần thêm hoặc node gốc không khớp");
        }

        for (Map.Entry<String, ObjectNode> entry : addedNodes.entrySet()) {
            String newId = requireNodeId(entry.getKey(), "node id");
            if (nodes.has(newId)) {
                throw new InvalidInputException("Node ID '" + newId + "' đã tồn tại trong cây giao diện");
            }
            if (entry.getValue() == null) {
                throw new InvalidInputException("Định nghĩa node '" + newId + "' không hợp lệ");
            }
        }

        for (Map.Entry<String, ObjectNode> entry : addedNodes.entrySet()) {
            nodes.set(entry.getKey(), entry.getValue().deepCopy());
        }

        ArrayNode children = getOrCreateChildren(parent);
        insertAt(children, addedRootId, op.index());

        // Project right after this add so sequential ops in the same turn stay consistent on FE.
        ObjectNode reactSubtree = reactUiConverter.toReactSubtree(nodes, addedRootId);
        return new ReactUiPatchOp(
                "add", parentId, op.index(), null, reactSubtree, null, null, false, null, false);
    }

    private ReactUiPatchOp applyUpdate(ObjectNode nodes, UiPatchOp op) {
        String targetId = requireNodeId(op.targetId(), "id");
        JsonNode targetRaw = nodes.get(targetId);
        if (!(targetRaw instanceof ObjectNode target)) {
            throw new InvalidInputException("Node cần cập nhật '" + targetId + "' không tồn tại");
        }
        if (op.props() == null && !op.bindPresent() && !op.actionPresent()) {
            throw new InvalidInputException("Thao tác upd cho '" + targetId + "' phải có ít nhất p, b hoặc a");
        }

        if (op.props() != null) {
            uiValidator.validateNoNul(op.props());
            ObjectNode propsObj = getOrCreateObject(target, "props");
            mergePropsWithStyle(propsObj, op.props());
        }

        if (op.bindPresent()) {
            if (op.bind() == null) {
                target.remove("bind");
            } else {
                if (!UiValidator.BIND_PATH_PATTERN.matcher(op.bind()).matches()) {
                    throw new InvalidInputException("Đường dẫn bind '" + op.bind() + "' không hợp lệ");
                }
                target.put("bind", op.bind());
            }
        }

        if (op.actionPresent()) {
            if (op.action() == null) {
                target.remove("action");
            } else {
                JsonNode nameNode = op.action().get("name");
                if (nameNode == null || !nameNode.isString() || nameNode.asString().isBlank()) {
                    throw new InvalidInputException("Trường action.name không được để trống");
                }
                uiValidator.validateNoNul(op.action());
                target.set("action", op.action().deepCopy());
            }
        }

        SanitizedNodeFields sanitized = reactUiConverter.sanitizeNodeFields(target);
        return new ReactUiPatchOp(
                "upd",
                null,
                null,
                targetId,
                null,
                sanitized.props(),
                sanitized.bind(),
                sanitized.bind() == null,
                sanitized.action(),
                sanitized.action() == null);
    }

    private ReactUiPatchOp applyRemove(ObjectNode nodes, String rootId, UiPatchOp op) {
        String targetId = requireNodeId(op.targetId(), "id");
        if (rootId.equals(targetId)) {
            throw new InvalidInputException("Không được phép xoá node gốc root");
        }
        if (!nodes.has(targetId)) {
            throw new InvalidInputException("Node cần xoá '" + targetId + "' không tồn tại");
        }

        detachFromParents(nodes, targetId);

        // Cascade remove targetId and all its descendants so no orphan nodes remain.
        Deque<String> toDelete = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        toDelete.push(targetId);
        while (!toDelete.isEmpty()) {
            String currentId = toDelete.pop();
            if (!seen.add(currentId)) {
                continue;
            }
            JsonNode currentNode = nodes.remove(currentId);
            if (currentNode != null && currentNode.has("children") && currentNode.get("children").isArray()) {
                for (JsonNode child : currentNode.get("children")) {
                    if (child.isString()) {
                        toDelete.push(child.asString());
                    }
                }
            }
        }
        return new ReactUiPatchOp("del", null, null, targetId, null, null, null, false, null, false);
    }

    private ReactUiPatchOp applyMove(ObjectNode nodes, String rootId, UiPatchOp op) {
        String targetId = requireNodeId(op.targetId(), "id");
        if (rootId.equals(targetId)) {
            throw new InvalidInputException("Không được phép di chuyển node gốc root");
        }
        if (!nodes.has(targetId)) {
            throw new InvalidInputException("Node cần di chuyển '" + targetId + "' không tồn tại");
        }
        String parentId = requireNodeId(op.parentId(), "par");
        if (targetId.equals(parentId)) {
            throw new InvalidInputException("Không thể di chuyển node vào chính nó");
        }
        ObjectNode newParent = requireContainerNode(nodes, parentId);
        if (isDescendant(nodes, targetId, parentId)) {
            throw new InvalidInputException("Không thể di chuyển node vào bên trong node con của chính nó");
        }

        detachFromParents(nodes, targetId);
        ArrayNode children = getOrCreateChildren(newParent);
        insertAt(children, targetId, op.index());
        return new ReactUiPatchOp("mov", parentId, op.index(), targetId, null, null, null, false, null, false);
    }

    private void mergePropsWithStyle(ObjectNode targetProps, ObjectNode patchProps) {
        for (Map.Entry<String, JsonNode> entry : patchProps.properties()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                targetProps.remove(key);
            } else if ("style".equals(key) && value.isObject()) {
                // Merge 1 level deep inside style so changing e.g. backgroundColor keeps padding/radius.
                ObjectNode styleTarget = getOrCreateObject(targetProps, "style");
                for (Map.Entry<String, JsonNode> styleEntry : ((ObjectNode) value).properties()) {
                    JsonNode styleVal = styleEntry.getValue();
                    if (styleVal == null || styleVal.isNull()) {
                        styleTarget.remove(styleEntry.getKey());
                    } else {
                        styleTarget.set(styleEntry.getKey(), styleVal.deepCopy());
                    }
                }
            } else {
                targetProps.set(key, value.deepCopy());
            }
        }
    }

    private void mergeObjects(ObjectNode target, ObjectNode patch) {
        for (Map.Entry<String, JsonNode> entry : patch.properties()) {
            String key = entry.getKey();
            JsonNode patchVal = entry.getValue();
            if (patchVal == null || patchVal.isNull()) {
                target.remove(key);
            } else if (patchVal instanceof ObjectNode patchObj) {
                JsonNode existing = target.get(key);
                if (existing instanceof ObjectNode existingObj) {
                    mergeObjects(existingObj, patchObj);
                } else {
                    target.set(key, stripNulls((ObjectNode) patchObj.deepCopy()));
                }
            } else {
                target.set(key, patchVal.deepCopy());
            }
        }
    }

    private ObjectNode stripNulls(ObjectNode objectNode) {
        List<String> keys = List.copyOf(objectNode.propertyNames());
        for (String key : keys) {
            JsonNode val = objectNode.get(key);
            if (val == null || val.isNull()) {
                objectNode.remove(key);
            } else if (val instanceof ObjectNode childObj) {
                stripNulls(childObj);
            }
        }
        return objectNode;
    }

    private static boolean isDescendant(ObjectNode nodes, String ancestorId, String candidateId) {
        Deque<String> stack = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        stack.push(ancestorId);
        while (!stack.isEmpty()) {
            String curr = stack.pop();
            if (!seen.add(curr)) {
                continue;
            }
            JsonNode node = nodes.get(curr);
            if (node == null || !node.has("children") || !node.get("children").isArray()) {
                continue;
            }
            for (JsonNode child : node.get("children")) {
                if (child.isString()) {
                    String childId = child.asString();
                    if (candidateId.equals(childId)) {
                        return true;
                    }
                    stack.push(childId);
                }
            }
        }
        return false;
    }

    private ObjectNode getOrCreateObject(ObjectNode parent, String field) {
        JsonNode existing = parent.get(field);
        if (existing instanceof ObjectNode obj) {
            return obj;
        }
        ObjectNode created = jsonMapper.createObjectNode();
        parent.set(field, created);
        return created;
    }

    private ObjectNode requireContainerNode(ObjectNode nodes, String parentId) {
        JsonNode parentRaw = nodes.get(parentId);
        if (!(parentRaw instanceof ObjectNode parentObj)) {
            throw new InvalidInputException("Node cha '" + parentId + "' không tồn tại");
        }
        String type = parentObj.path("type").asString("");
        if (!UiValidator.CONTAINER_TYPES.contains(type)) {
            throw new InvalidInputException("Node cha '" + parentId + "' (" + type + ") không phải container");
        }
        return parentObj;
    }

    private ArrayNode getOrCreateChildren(ObjectNode parent) {
        JsonNode existing = parent.get("children");
        if (existing instanceof ArrayNode arr) {
            return arr;
        }
        ArrayNode created = jsonMapper.createArrayNode();
        parent.set("children", created);
        return created;
    }

    private static void insertAt(ArrayNode children, String childId, Integer index) {
        if (index == null) {
            children.add(childId);
            return;
        }
        if (index < 0 || index > children.size()) {
            throw new InvalidInputException("Vị trí idx=" + index + " nằm ngoài phạm vi children (0.." + children.size() + ")");
        }
        children.insert(index, childId);
    }

    private static void detachFromParents(ObjectNode nodes, String targetId) {
        for (Map.Entry<String, JsonNode> entry : nodes.properties()) {
            JsonNode node = entry.getValue();
            if (node.isObject() && node.has("children") && node.get("children").isArray()) {
                ArrayNode children = (ArrayNode) node.get("children");
                for (int i = children.size() - 1; i >= 0; i--) {
                    if (children.get(i).isString() && targetId.equals(children.get(i).asString())) {
                        children.remove(i);
                    }
                }
            }
        }
    }

    private String requireNodeId(String id, String fieldLabel) {
        if (!uiValidator.isValidNodeId(id)) {
            throw new InvalidInputException("Định dạng " + fieldLabel + " không hợp lệ");
        }
        return id;
    }
}
