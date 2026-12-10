package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.PatchUiRequest.UiPatchOp;
import com.a2ui.springboot.exception.InvalidInputException;
import java.util.ArrayDeque;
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
 * Pure, atomic patch engine for {@code chat_ui} (targetId-based node operations) and
 * {@code chat_state} (RFC 7386 JSON Merge Patch).
 *
 * <p>All mutations run on a deep copy in memory and are validated by {@link UiValidator} before
 * returning, ensuring a failing operation never leaves a half-applied state.
 */
@Component
@RequiredArgsConstructor
public class UiPatcher {

    private final UiValidator uiValidator;
    private final JsonMapper jsonMapper;

    /**
     * Applies an ordered list of UI operations ({@code update}, {@code add}, {@code remove},
     * {@code move}) to a deep copy of {@code currentUi} and validates the final tree.
     *
     * @param currentUi existing validated UI JSON object
     * @param ops non-empty list of patch operations
     * @return new validated UI JSON object after all operations succeed
     * @throws InvalidInputException if any operation is malformed, targets an invalid node, or
     *     produces an invalid UI tree (cycle, orphan, overflow, disallowed type)
     */
    public JsonNode applyUiOps(JsonNode currentUi, List<UiPatchOp> ops) {
        if (ops == null || ops.isEmpty()) {
            throw new InvalidInputException("Danh sách thao tác ops không được để trống");
        }

        ObjectNode working = (ObjectNode) currentUi.deepCopy();
        String rootId = working.get("root").asString();
        ObjectNode nodes = (ObjectNode) working.get("nodes");

        for (UiPatchOp op : ops) {
            if (op == null || op.op() == null || op.op().isBlank()) {
                throw new InvalidInputException("Thao tác op không được để trống");
            }
            switch (op.op().trim()) {
                case "update" -> applyUpdate(nodes, op);
                case "add" -> applyAdd(nodes, op);
                case "remove" -> applyRemove(nodes, rootId, op);
                case "move" -> applyMove(nodes, rootId, op);
                default -> throw new InvalidInputException("Thao tác op không được hỗ trợ");
            }
        }

        // Validate the entire resulting graph atomically (catches cycles, orphans, limits).
        uiValidator.validateUi(working);
        return working;
    }

    /**
     * Applies an RFC 7386 JSON Merge Patch onto a deep copy of {@code currentState}.
     *
     * <p>Object fields are merged recursively; {@code null} values delete keys; arrays and
     * primitives replace existing values wholesale.
     *
     * @param currentState existing stored state JSON object
     * @param patch JSON object containing keys to merge or delete
     * @return new validated state JSON object
     * @throws InvalidInputException if {@code patch} is not a JSON object or violates depth/NUL limits
     */
    public JsonNode applyStateMergePatch(JsonNode currentState, JsonNode patch) {
        uiValidator.validateStateObject(patch);
        ObjectNode working = (ObjectNode) currentState.deepCopy();
        mergeObjects(working, (ObjectNode) patch);
        uiValidator.validateStateObject(working);
        return working;
    }

    private void applyUpdate(ObjectNode nodes, UiPatchOp op) {
        String targetId = requireTargetId(op.targetId());
        JsonNode targetRaw = nodes.get(targetId);
        if (targetRaw == null || !targetRaw.isObject()) {
            throw new InvalidInputException("Node cần cập nhật không tồn tại");
        }
        if (op.props() == null || !op.props().isObject()) {
            throw new InvalidInputException("Thao tác update cần trường props dạng JSON object");
        }
        uiValidator.validateNoNul(op.props());

        ObjectNode target = (ObjectNode) targetRaw;
        ObjectNode propsObj;
        JsonNode existingProps = target.get("props");
        if (existingProps != null && existingProps.isObject()) {
            propsObj = (ObjectNode) existingProps;
        } else {
            propsObj = jsonMapper.createObjectNode();
            target.set("props", propsObj);
        }

        // Shallow merge into props; explicit null deletes the property key.
        for (Map.Entry<String, JsonNode> entry : op.props().properties()) {
            if (entry.getValue().isNull()) {
                propsObj.remove(entry.getKey());
            } else {
                propsObj.set(entry.getKey(), entry.getValue().deepCopy());
            }
        }
    }

    private void applyAdd(ObjectNode nodes, UiPatchOp op) {
        String parentId = requireParentId(op.parentId());
        ObjectNode parent = requireContainerNode(nodes, parentId);
        if (op.node() == null || !op.node().isObject()) {
            throw new InvalidInputException("Thao tác add cần trường node dạng JSON object");
        }

        ObjectNode newNodeCopy = (ObjectNode) op.node().deepCopy();
        JsonNode idNode = newNodeCopy.remove("id");
        if (idNode == null || !idNode.isString() || !uiValidator.isValidNodeId(idNode.asString())) {
            throw new InvalidInputException("Node thêm mới phải có trường id hợp lệ");
        }
        String newId = idNode.asString();
        if (nodes.has(newId)) {
            throw new InvalidInputException("Node ID đã tồn tại trong cây giao diện");
        }

        ArrayNode children = getOrCreateChildren(parent);
        insertAt(children, newId, op.index());
        nodes.set(newId, newNodeCopy);
    }

    private void applyRemove(ObjectNode nodes, String rootId, UiPatchOp op) {
        String targetId = requireTargetId(op.targetId());
        if (rootId.equals(targetId)) {
            throw new InvalidInputException("Không được phép xoá node gốc root");
        }
        if (!nodes.has(targetId)) {
            throw new InvalidInputException("Node cần xoá không tồn tại");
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
    }

    private void applyMove(ObjectNode nodes, String rootId, UiPatchOp op) {
        String targetId = requireTargetId(op.targetId());
        if (rootId.equals(targetId)) {
            throw new InvalidInputException("Không được phép di chuyển node gốc root");
        }
        if (!nodes.has(targetId)) {
            throw new InvalidInputException("Node cần di chuyển không tồn tại");
        }
        String parentId = requireParentId(op.parentId());
        if (targetId.equals(parentId)) {
            throw new InvalidInputException("Không thể di chuyển node vào chính nó");
        }
        ObjectNode newParent = requireContainerNode(nodes, parentId);

        detachFromParents(nodes, targetId);
        ArrayNode children = getOrCreateChildren(newParent);
        insertAt(children, targetId, op.index());
    }

    private void mergeObjects(ObjectNode target, ObjectNode patch) {
        for (Map.Entry<String, JsonNode> entry : patch.properties()) {
            String key = entry.getKey();
            JsonNode patchVal = entry.getValue();
            if (patchVal.isNull()) {
                target.remove(key);
            } else if (patchVal.isObject()) {
                JsonNode existing = target.get(key);
                if (existing != null && existing.isObject()) {
                    mergeObjects((ObjectNode) existing, (ObjectNode) patchVal);
                } else {
                    target.set(key, stripNulls((ObjectNode) patchVal.deepCopy()));
                }
            } else {
                target.set(key, patchVal.deepCopy());
            }
        }
    }

    /**
     * Per RFC 7386, when a new object branch is introduced by a merge patch, any {@code null}
     * members inside that branch must be omitted rather than stored as literal {@code null}.
     */
    private ObjectNode stripNulls(ObjectNode objectNode) {
        List<String> keys = List.copyOf(objectNode.propertyNames());
        for (String key : keys) {
            JsonNode val = objectNode.get(key);
            if (val.isNull()) {
                objectNode.remove(key);
            } else if (val.isObject()) {
                stripNulls((ObjectNode) val);
            }
        }
        return objectNode;
    }

    private ObjectNode requireContainerNode(ObjectNode nodes, String parentId) {
        JsonNode parentRaw = nodes.get(parentId);
        if (parentRaw == null || !parentRaw.isObject()) {
            throw new InvalidInputException("Node cha parentId không tồn tại");
        }
        JsonNode typeNode = parentRaw.get("type");
        if (typeNode == null || !typeNode.isString()
                || !UiValidator.CONTAINER_TYPES.contains(typeNode.asString())) {
            throw new InvalidInputException("Node cha parentId không phải loại container");
        }
        return (ObjectNode) parentRaw;
    }

    private ArrayNode getOrCreateChildren(ObjectNode parent) {
        JsonNode existing = parent.get("children");
        if (existing != null && existing.isArray()) {
            return (ArrayNode) existing;
        }
        ArrayNode created = jsonMapper.createArrayNode();
        parent.set("children", created);
        return created;
    }

    private void insertAt(ArrayNode children, String childId, Integer index) {
        if (index == null) {
            children.add(childId);
            return;
        }
        if (index < 0 || index > children.size()) {
            throw new InvalidInputException("Vị trí index chèn node nằm ngoài phạm vi hợp lệ");
        }
        children.insert(index, childId);
    }

    private void detachFromParents(ObjectNode nodes, String targetId) {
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

    private String requireTargetId(String targetId) {
        if (!uiValidator.isValidNodeId(targetId)) {
            throw new InvalidInputException("targetId không hợp lệ");
        }
        return targetId;
    }

    private String requireParentId(String parentId) {
        if (!uiValidator.isValidNodeId(parentId)) {
            throw new InvalidInputException("parentId không hợp lệ");
        }
        return parentId;
    }
}
