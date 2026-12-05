package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.UiPatchEnvelopeResponse.StatePatchDto;
import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Atomic validator and applier for independent STATE_PATCH and UI_PATCH operations on canonical A2UI surfaces.
 */
@Component
public class A2uiPatchEngine {

    private final A2uiCatalog catalog;
    private final A2uiValidator validator;
    private final A2uiCompactCodec compactCodec;
    private final ObjectMapper objectMapper;

    public A2uiPatchEngine(ObjectMapper objectMapper) {
        this(new A2uiCatalog(List.of()), new A2uiValidator(objectMapper), objectMapper);
    }

    @Autowired
    public A2uiPatchEngine(A2uiCatalog catalog, A2uiValidator validator, ObjectMapper objectMapper) {
        this.catalog = catalog;
        this.validator = validator;
        this.compactCodec = new A2uiCompactCodec(catalog, objectMapper);
        this.objectMapper = objectMapper;
    }

    public record AppliedPatchResult(
            String nextCanonicalDocJson,
            String nextCompactDocJson,
            String nextStateJson,
            Map<String, Object> nextStateMap,
            StatePatchDto statePatch,
            List<JsonNode> compactUiPatch
    ) {
    }

    public AppliedPatchResult apply(
            String currentCanonicalDocJson,
            String currentStateJson,
            JsonNode rawPatchEnvelope,
            Set<String> lockedOnceButtonIds
    ) {
        return applyInternal(
                currentCanonicalDocJson,
                currentStateJson,
                rawPatchEnvelope,
                lockedOnceButtonIds,
                ChatConstraints.MAX_PATCH_BYTES
        );
    }

    AppliedPatchResult applyServerPatch(
            String currentCanonicalDocJson,
            String currentStateJson,
            JsonNode rawPatchEnvelope,
            Set<String> lockedOnceButtonIds
    ) {
        return applyInternal(
                currentCanonicalDocJson,
                currentStateJson,
                rawPatchEnvelope,
                lockedOnceButtonIds,
                ChatConstraints.MAX_A2UI_PAYLOAD_BYTES
        );
    }

    private AppliedPatchResult applyInternal(
            String currentCanonicalDocJson,
            String currentStateJson,
            JsonNode rawPatchEnvelope,
            Set<String> lockedOnceButtonIds,
            int maxPatchBytes
    ) {
        if (rawPatchEnvelope == null || !rawPatchEnvelope.isObject()) {
            throw new InvalidUiPatchException("Patch payload must be a JSON object");
        }
        try {
            A2uiCompactCodec.rejectDangerousKeysDeep(rawPatchEnvelope, 1);
        } catch (LlmException ex) {
            throw new InvalidUiPatchException(ex.getMessage(), ex);
        }

        String rawPatchBytes = objectMapper.writeValueAsString(rawPatchEnvelope);
        if (rawPatchBytes.getBytes(StandardCharsets.UTF_8).length > maxPatchBytes) {
            throw new InvalidUiPatchException("Patch payload exceeds " + (maxPatchBytes / 1024) + "KB limit");
        }

        JsonNode statePatchNode = rawPatchEnvelope.get("statePatch");
        JsonNode uiPatchNode = rawPatchEnvelope.get("uiPatch");

        Map<String, Object> workingState = parseStateMap(currentStateJson);
        StatePatchDto appliedStatePatch = applyStatePatch(workingState, statePatchNode);

        JsonNode workingDocTree = objectMapper.readTree(currentCanonicalDocJson);
        if (!(workingDocTree instanceof ObjectNode objTree)) {
            throw new InvalidUiPatchException("Stored surface document is unreadable");
        }
        ObjectNode nextDoc = objTree.deepCopy();
        A2uiNodeIds.backfillContainerIds(nextDoc, catalog);

        List<JsonNode> compactUiOps = applyUiPatchArray(nextDoc, uiPatchNode);

        boolean hasStateChange = appliedStatePatch != null
                && (!appliedStatePatch.set().isEmpty() || !appliedStatePatch.unset().isEmpty());
        if (!hasStateChange && compactUiOps.isEmpty()) {
            throw new InvalidUiPatchException("Patch must contain at least one statePatch or uiPatch change");
        }

        String nextCanonicalDocJson;
        String nextCompactDocJson;
        A2uiValidator.SurfaceMetadata nextMetadata;
        try {
            nextCanonicalDocJson = validator.validateAndCanonicalize(nextDoc);
            JsonNode canonicalTree = objectMapper.readTree(nextCanonicalDocJson);
            nextCompactDocJson = validator.validateAndCompact(canonicalTree);
            nextMetadata = validator.extractSurfaceMetadata(canonicalTree);
        } catch (LlmException ex) {
            throw new InvalidUiPatchException(ex.getMessage(), ex);
        }

        validateStateConsistency(workingState, appliedStatePatch, nextMetadata);
        validateLockedOnceButtons(nextMetadata, lockedOnceButtonIds);

        String nextStateJson = serializeAndCheckStateBounds(workingState);
        return new AppliedPatchResult(
                nextCanonicalDocJson,
                nextCompactDocJson,
                nextStateJson,
                Collections.unmodifiableMap(workingState),
                hasStateChange ? appliedStatePatch : null,
                compactUiOps
        );
    }

    private StatePatchDto applyStatePatch(Map<String, Object> workingState, JsonNode statePatchNode) {
        if (statePatchNode == null || statePatchNode.isNull()) {
            return null;
        }
        if (!statePatchNode.isObject()) {
            throw new InvalidUiPatchException("statePatch must be an object");
        }

        Map<String, Object> setOut = new LinkedHashMap<>();
        List<String> unsetOut = new ArrayList<>();

        JsonNode setNode = statePatchNode.get("set");
        if (setNode != null && !setNode.isNull()) {
            if (!setNode.isObject()) {
                throw new InvalidUiPatchException("statePatch.set must be an object");
            }
            for (Map.Entry<String, JsonNode> entry : setNode.properties()) {
                try {
                    String key = validator.validateStateKey(entry.getKey());
                    Object val = validator.validateStatePrimitive(key, entry.getValue());
                    workingState.put(key, val);
                    setOut.put(key, val);
                } catch (LlmException ex) {
                    throw new InvalidUiPatchException(ex.getMessage(), ex);
                }
            }
        }

        JsonNode unsetNode = statePatchNode.get("unset");
        if (unsetNode != null && !unsetNode.isNull()) {
            if (!unsetNode.isArray()) {
                throw new InvalidUiPatchException("statePatch.unset must be an array");
            }
            for (JsonNode item : unsetNode) {
                if (!item.isString()) {
                    throw new InvalidUiPatchException("statePatch.unset items must be strings");
                }
                try {
                    String key = validator.validateStateKey(item.asString());
                    if (setOut.containsKey(key)) {
                        throw new InvalidUiPatchException("Cannot both set and unset key: " + key);
                    }
                    workingState.remove(key);
                    unsetOut.add(key);
                } catch (LlmException ex) {
                    throw new InvalidUiPatchException(ex.getMessage(), ex);
                }
            }
        }

        if (setOut.isEmpty() && unsetOut.isEmpty()) {
            return null;
        }
        return new StatePatchDto(Collections.unmodifiableMap(setOut), List.copyOf(unsetOut));
    }

    private List<JsonNode> applyUiPatchArray(ObjectNode doc, JsonNode uiPatchNode) {
        if (uiPatchNode == null || uiPatchNode.isNull()) {
            return List.of();
        }
        if (!uiPatchNode.isArray()) {
            throw new InvalidUiPatchException("uiPatch must be an array");
        }
        if (uiPatchNode.size() > ChatConstraints.MAX_PATCH_OPS) {
            throw new InvalidUiPatchException("uiPatch exceeds max " + ChatConstraints.MAX_PATCH_OPS + " ops");
        }

        List<JsonNode> compactOps = new ArrayList<>(uiPatchNode.size());
        for (JsonNode opNode : uiPatchNode) {
            if (opNode == null || !opNode.isObject()) {
                throw new InvalidUiPatchException("Each uiPatch entry must be an object");
            }
            String op = opNode.path("op").asString("");
            JsonNode compactOp = switch (op) {
                case "updateProps" -> applyUpdateProps(doc, opNode);
                case "replaceNode" -> applyReplaceNode(doc, opNode);
                case "insertChild" -> applyInsertChild(doc, opNode);
                case "removeNode" -> applyRemoveNode(doc, opNode);
                default -> throw new InvalidUiPatchException("Unsupported uiPatch op: " + op);
            };
            compactOps.add(compactOp);
        }
        return List.copyOf(compactOps);
    }

    private JsonNode applyUpdateProps(ObjectNode doc, JsonNode opNode) {
        String requestedId = requireTargetId(opNode, "id");
        JsonNode rawProps = opNode.get("props");
        if (rawProps == null || !rawProps.isObject() || rawProps.isEmpty()) {
            throw new InvalidUiPatchException("updateProps requires a non-empty 'props' object");
        }

        String targetId = resolveTargetOrRootId(doc.get("root"), requestedId);
        ObjectNode target = findUniqueNodeById(doc.get("root"), targetId);
        if (target == null) {
            throw new InvalidUiPatchException("Target node not found: " + requestedId);
        }

        String type = target.path("type").asString("");
        A2uiComponentSpec spec = catalog.findByName(type);
        if (spec == null) {
            throw new InvalidUiPatchException("Unknown target component type: " + type);
        }

        ObjectNode canonicalProps;
        try {
            canonicalProps = compactCodec.decodeCompactProps(spec, rawProps);
        } catch (LlmException ex) {
            throw new InvalidUiPatchException(ex.getMessage(), ex);
        }
        for (Map.Entry<String, JsonNode> entry : canonicalProps.properties()) {
            target.set(entry.getKey(), entry.getValue());
        }

        ObjectNode compactProps = compactCodec.encodeCompactProps(spec, canonicalProps);
        ObjectNode outOp = objectMapper.createObjectNode();
        outOp.put("op", "updateProps");
        outOp.put("id", targetId);
        outOp.set("props", compactProps);
        return outOp;
    }

    private JsonNode applyReplaceNode(ObjectNode doc, JsonNode opNode) {
        String requestedId = requireTargetId(opNode, "id");
        ObjectNode newCanonical = decodePatchNode(opNode.get("node"));

        JsonNode root = doc.get("root");
        String targetId = resolveTargetOrRootId(root, requestedId);
        if (root != null && targetId.equals(root.path("id").asString(""))) {
            if (!newCanonical.hasNonNull("id") || newCanonical.path("id").asString("").isBlank()) {
                newCanonical.put("id", targetId);
            }
            doc.set("root", newCanonical);
        } else {
            boolean replaced = replaceChildById(root, targetId, newCanonical);
            if (!replaced) {
                throw new InvalidUiPatchException("Target node not found: " + requestedId);
            }
        }
        A2uiNodeIds.backfillSubtreeContainerIds(doc, newCanonical, catalog);

        ObjectNode outOp = objectMapper.createObjectNode();
        outOp.put("op", "replaceNode");
        outOp.put("id", targetId);
        outOp.set("node", compactCodec.encodeCompactNode(newCanonical));
        return outOp;
    }

    private JsonNode applyInsertChild(ObjectNode doc, JsonNode opNode) {
        String requestedParentId = requireTargetId(opNode, "parentId");
        String parentId = resolveTargetOrRootId(doc.get("root"), requestedParentId);
        ObjectNode parent = findUniqueNodeById(doc.get("root"), parentId);
        if (parent == null) {
            throw new InvalidUiPatchException("Parent container node not found: " + requestedParentId);
        }

        String parentType = parent.path("type").asString("");
        A2uiComponentSpec parentSpec = catalog.findByName(parentType);
        if (parentSpec == null || parentSpec.childPolicy() == ChildPolicy.NONE) {
            throw new InvalidUiPatchException("Target parentId is not a container: " + parentId);
        }

        JsonNode childrenNode = parent.get("children");
        ArrayNode children = childrenNode instanceof ArrayNode arr ? arr : objectMapper.createArrayNode();
        if (!parent.has("children")) {
            parent.set("children", children);
        }

        int index = children.size();
        if (opNode.has("index") && !opNode.get("index").isNull()) {
            JsonNode idxNode = opNode.get("index");
            if (!idxNode.isInt() && !idxNode.isLong()) {
                throw new InvalidUiPatchException("insertChild 'index' must be an integer");
            }
            long rawIdx = idxNode.asLong();
            if (rawIdx < 0 || rawIdx > children.size()) {
                throw new InvalidUiPatchException("insertChild index out of bounds: " + rawIdx);
            }
            index = (int) rawIdx;
        }

        ObjectNode newCanonical = decodePatchNode(opNode.get("node"));
        A2uiNodeIds.backfillSubtreeContainerIds(doc, newCanonical, catalog);
        children.insert(index, newCanonical);

        ObjectNode outOp = objectMapper.createObjectNode();
        outOp.put("op", "insertChild");
        outOp.put("parentId", parentId);
        outOp.put("index", index);
        outOp.set("node", compactCodec.encodeCompactNode(newCanonical));
        return outOp;
    }

    private JsonNode applyRemoveNode(ObjectNode doc, JsonNode opNode) {
        String requestedId = requireTargetId(opNode, "id");
        JsonNode root = doc.get("root");
        String targetId = resolveTargetOrRootId(root, requestedId);
        if (root != null && targetId.equals(root.path("id").asString(""))) {
            throw new InvalidUiPatchException("Cannot remove root node");
        }
        boolean removed = removeChildById(root, targetId);
        if (!removed) {
            throw new InvalidUiPatchException("Target node not found: " + requestedId);
        }

        ObjectNode outOp = objectMapper.createObjectNode();
        outOp.put("op", "removeNode");
        outOp.put("id", targetId);
        return outOp;
    }

    private String resolveTargetOrRootId(JsonNode root, String requestedId) {
        boolean literalExists = findUniqueNodeById(root, requestedId) != null;
        return A2uiNodeIds.resolveTargetOrRootId(root, requestedId, literalExists);
    }

    private ObjectNode decodePatchNode(JsonNode rawNode) {
        if (rawNode == null || !rawNode.isObject()) {
            throw new InvalidUiPatchException("Patch 'node' must be a compact v:1 JSON object");
        }
        try {
            return compactCodec.decodeCompactNode(rawNode);
        } catch (LlmException ex) {
            throw new InvalidUiPatchException(ex.getMessage(), ex);
        }
    }

    private static String requireTargetId(JsonNode opNode, String field) {
        JsonNode idNode = opNode.get(field);
        if (idNode == null || !idNode.isString() || idNode.asString().isBlank()) {
            throw new InvalidUiPatchException("Missing or invalid '" + field + "' in uiPatch");
        }
        return idNode.asString().strip();
    }

    private ObjectNode findUniqueNodeById(JsonNode node, String targetId) {
        List<ObjectNode> matches = new ArrayList<>();
        collectMatches(node, targetId, matches);
        if (matches.isEmpty()) {
            return null;
        }
        if (matches.size() > 1) {
            throw new InvalidUiPatchException("Ambiguous duplicate id in surface: " + targetId);
        }
        return matches.get(0);
    }

    private static void collectMatches(JsonNode node, String targetId, List<ObjectNode> out) {
        if (node == null || !node.isObject()) {
            return;
        }
        if (targetId.equals(node.path("id").asString(""))) {
            out.add((ObjectNode) node);
        }
        JsonNode children = node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                collectMatches(child, targetId, out);
            }
        }
    }

    private static boolean replaceChildById(JsonNode node, String targetId, ObjectNode replacement) {
        if (node == null || !node.isObject()) {
            return false;
        }
        JsonNode children = node.get("children");
        if (children instanceof ArrayNode arr) {
            for (int i = 0; i < arr.size(); i++) {
                JsonNode child = arr.get(i);
                if (child.isObject() && targetId.equals(child.path("id").asString(""))) {
                    arr.set(i, replacement);
                    return true;
                }
                if (replaceChildById(child, targetId, replacement)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean removeChildById(JsonNode node, String targetId) {
        if (node == null || !node.isObject()) {
            return false;
        }
        JsonNode children = node.get("children");
        if (children instanceof ArrayNode arr) {
            for (int i = 0; i < arr.size(); i++) {
                JsonNode child = arr.get(i);
                if (child.isObject() && targetId.equals(child.path("id").asString(""))) {
                    arr.remove(i);
                    return true;
                }
                if (removeChildById(child, targetId)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Map<String, Object> parseStateMap(String currentStateJson) {
        if (currentStateJson == null || currentStateJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            JsonNode tree = objectMapper.readTree(currentStateJson);
            return validator.validateStateObject(tree);
        } catch (LlmException ex) {
            throw new InvalidUiPatchException(ex.getMessage(), ex);
        }
    }

    private void validateStateConsistency(
            Map<String, Object> nextState,
            StatePatchDto statePatch,
            A2uiValidator.SurfaceMetadata nextMetadata
    ) {
        if (statePatch != null) {
            for (String unsetKey : statePatch.unset()) {
                if (nextMetadata.requiredBindKeys().contains(unsetKey)) {
                    throw new InvalidUiPatchException(
                            "Cannot unset state key still bound without fallback: " + unsetKey
                    );
                }
            }
        }
        for (String boundKey : nextMetadata.requiredBindKeys()) {
            if (!nextState.containsKey(boundKey) && !nextMetadata.inputFields().containsKey(boundKey)) {
                throw new InvalidUiPatchException(
                        "Bound node requires state key '" + boundKey + "' or fallback text/label"
                );
            }
        }
    }

    private static void validateLockedOnceButtons(
            A2uiValidator.SurfaceMetadata nextMetadata,
            Set<String> lockedOnceButtonIds
    ) {
        if (lockedOnceButtonIds == null || lockedOnceButtonIds.isEmpty()) {
            return;
        }
        for (String lockedId : lockedOnceButtonIds) {
            A2uiValidator.ButtonSpec spec = nextMetadata.buttons().get(lockedId);
            if (spec != null && !spec.disabled()) {
                throw new InvalidUiPatchException(
                        "Cannot enable or reuse locked once-button id: " + lockedId
                );
            }
        }
    }

    private String serializeAndCheckStateBounds(Map<String, Object> state) {
        if (state.size() > ChatConstraints.MAX_STATE_KEYS) {
            throw new InvalidUiPatchException("State exceeds max keys limit (" + ChatConstraints.MAX_STATE_KEYS + ")");
        }
        String json = objectMapper.writeValueAsString(state);
        if (json.getBytes(StandardCharsets.UTF_8).length > ChatConstraints.MAX_STATE_BYTES) {
            throw new InvalidUiPatchException("State exceeds 4KB limit");
        }
        return json;
    }
}
