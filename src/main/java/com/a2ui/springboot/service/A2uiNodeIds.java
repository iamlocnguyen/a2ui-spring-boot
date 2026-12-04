package com.a2ui.springboot.service;

import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import java.util.HashSet;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Deterministic, idempotent container ID backfill and safe root alias resolution for A2UI surfaces.
 */
final class A2uiNodeIds {

    static final Set<String> ROOT_ALIASES = Set.of("root", "r", "$root");

    private A2uiNodeIds() {
    }

    static void backfillContainerIds(JsonNode canonicalDoc, A2uiCatalog catalog) {
        if (!(canonicalDoc instanceof ObjectNode doc) || !(doc.get("root") instanceof ObjectNode root)) {
            return;
        }
        Set<String> used = new HashSet<>();
        collectIds(root, used);

        if (isMissingId(root)) {
            String rootId = nextFreeRootId(used);
            root.put("id", rootId);
            used.add(rootId);
        }

        int[] counter = {1};
        assignChildContainers(root.get("children"), used, counter, catalog);
    }

    static void backfillSubtreeContainerIds(JsonNode fullDoc, ObjectNode subtreeRoot, A2uiCatalog catalog) {
        if (subtreeRoot == null) {
            return;
        }
        Set<String> used = new HashSet<>();
        if (fullDoc instanceof ObjectNode doc) {
            collectIds(doc.get("root"), used);
        }
        collectIds(subtreeRoot, used);

        int[] counter = {1};
        if (isContainer(subtreeRoot, catalog) && isMissingId(subtreeRoot)) {
            String cid = nextFreeContainerId(used, counter);
            subtreeRoot.put("id", cid);
        }
        assignChildContainers(subtreeRoot.get("children"), used, counter, catalog);
    }

    static String resolveTargetOrRootId(JsonNode root, String requestedId, boolean existsLiterally) {
        if (existsLiterally || !(root instanceof ObjectNode rootObj)) {
            return requestedId;
        }
        if (ROOT_ALIASES.contains(requestedId)) {
            String rootId = rootObj.path("id").asString("");
            if (!rootId.isBlank()) {
                return rootId;
            }
        }
        return requestedId;
    }

    private static void assignChildContainers(
            JsonNode childrenNode,
            Set<String> used,
            int[] counter,
            A2uiCatalog catalog
    ) {
        if (!(childrenNode instanceof ArrayNode children)) {
            return;
        }
        for (JsonNode child : children) {
            if (child instanceof ObjectNode childObj) {
                if (isContainer(childObj, catalog) && isMissingId(childObj)) {
                    childObj.put("id", nextFreeContainerId(used, counter));
                }
                assignChildContainers(childObj.get("children"), used, counter, catalog);
            }
        }
    }

    private static boolean isContainer(ObjectNode node, A2uiCatalog catalog) {
        String type = node.path("type").asString("");
        A2uiComponentSpec spec = catalog.findByName(type);
        return spec != null && spec.childPolicy() != ChildPolicy.NONE;
    }

    private static boolean isMissingId(ObjectNode node) {
        JsonNode idNode = node.get("id");
        return idNode == null || idNode.isNull() || idNode.asString("").isBlank();
    }

    private static void collectIds(JsonNode node, Set<String> used) {
        if (!(node instanceof ObjectNode obj)) {
            return;
        }
        String id = obj.path("id").asString("");
        if (!id.isBlank()) {
            used.add(id);
        }
        JsonNode children = obj.get("children");
        if (children instanceof ArrayNode arr) {
            for (JsonNode child : arr) {
                collectIds(child, used);
            }
        }
    }

    private static String nextFreeRootId(Set<String> used) {
        if (!used.contains("root")) {
            return "root";
        }
        int i = 1;
        while (used.contains("root_" + i)) {
            i++;
        }
        return "root_" + i;
    }

    private static String nextFreeContainerId(Set<String> used, int[] counter) {
        String id;
        do {
            id = "c" + (counter[0]++);
        } while (used.contains(id) || ROOT_ALIASES.contains(id));
        used.add(id);
        return id;
    }
}
