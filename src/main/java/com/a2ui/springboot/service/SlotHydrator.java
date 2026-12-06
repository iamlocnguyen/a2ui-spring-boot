package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.SqlConstraints;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import com.a2ui.springboot.service.SqlExecutionService.ColumnMeta;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import com.a2ui.springboot.service.SqlViewAssembler.BoundedTablePayload;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Validates LLM UI skeleton trees and hydrates server-bound Table (`tbl`) and value (`val`) slots from verified SQL results.
 */
final class SlotHydrator {

    private static final Pattern QUERY_ID_RE = Pattern.compile("^q[1-9]$");
    private static final Pattern REFRESH_ACTION_RE = Pattern.compile("^sql_refresh(?:_(q[1-9]))?$");

    private SlotHydrator() {
    }

    static String validateSkeletonAndHydrate(
            JsonNode rawLlmTree,
            Map<String, SqlResultSet> results,
            ObjectMapper objectMapper,
            SqlViewAssembler assembler,
            A2uiValidator validator
    ) {
        if (rawLlmTree == null || !rawLlmTree.isObject()) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [NOT_OBJECT]");
        }
        A2uiCompactCodec.rejectDangerousKeysDeep(rawLlmTree, 1);

        String skeletonJson = objectMapper.writeValueAsString(rawLlmTree);
        if (skeletonJson.getBytes(StandardCharsets.UTF_8).length > ChatConstraints.MAX_A2UI_PAYLOAD_BYTES) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [SKELETON_EXCEEDS_16KB]");
        }

        if (rawLlmTree.has("version") || rawLlmTree.has("root")) {
            // Reject literal Table inside legacy format too; normalize only if no slots
            checkNoLiteralTableAndValidateSkeleton(rawLlmTree.get("root"), 1, new Counter(), results);
            return validator.validateAndCompact(rawLlmTree);
        }

        JsonNode root = rawLlmTree.get("r");
        if (root == null || !root.isObject()) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [MISSING_COMPACT_ROOT r]");
        }

        Counter counter = new Counter();
        checkNoLiteralTableAndValidateSkeleton(root, 1, counter, results);

        if (counter.tableSlots == 0 && counter.valSlots == 0) {
            return validator.validateAndCompact(rawLlmTree);
        }

        ObjectNode hydratedDoc = (ObjectNode) rawLlmTree.deepCopy();
        int perTableBudget = Math.max(
                3 * 1024,
                SqlConstraints.TABLE_BYTE_BUDGET / Math.max(1, counter.tableSlots)
        );
        Map<String, Integer> tblSlotIndexByQuery = new HashMap<>();
        ObjectNode hydratedRoot = hydrateNode(
                (ObjectNode) hydratedDoc.get("r"),
                results,
                objectMapper,
                assembler,
                perTableBudget,
                tblSlotIndexByQuery
        );
        hydratedDoc.set("r", hydratedRoot);

        return validator.validateAndCompact(hydratedDoc);
    }

    private static void checkNoLiteralTableAndValidateSkeleton(
            JsonNode node,
            int depth,
            Counter counter,
            Map<String, SqlResultSet> results
    ) {
        if (depth > ChatConstraints.MAX_A2UI_DEPTH) {
            throw new LlmException(
                    ErrorCode.INVALID_OUTPUT,
                    "FIX: [DEPTH " + depth + ">" + ChatConstraints.MAX_A2UI_DEPTH + "]"
            );
        }
        counter.nodes++;
        if (counter.nodes > ChatConstraints.MAX_A2UI_NODES) {
            throw new LlmException(
                    ErrorCode.INVALID_OUTPUT,
                    "FIX: [NODES " + counter.nodes + ">" + ChatConstraints.MAX_A2UI_NODES + "]"
            );
        }
        if (node == null || !node.isObject()) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [NODE_NOT_OBJECT]");
        }

        String type = node.path("t").asString(node.path("type").asString(""));
        if ("tbl".equals(type) || "Table".equals(type)) {
            if (node.has("cols") || node.has("columns") || node.has("rw") || node.has("rows")) {
                throw new LlmException(
                        ErrorCode.INVALID_OUTPUT,
                        "FIX: [LITERAL_TABLE_FORBIDDEN -> use {\"t\":\"tbl\",\"q\":\"q1\"}]"
                );
            }
            String qKey = requireValidQueryKey(node, results);
            counter.tableSlots++;
            if (qKey == null) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [UNKNOWN_QUERY_KEY]");
            }
            return;
        }

        if ("val".equals(type)) {
            String qKey = requireValidQueryKey(node, results);
            validateValSlot(node, results.get(qKey));
            counter.valSlots++;
            return;
        }

        if ("btn".equals(type) || "Button".equals(type)) {
            String act = node.path("act").asString(node.path("action").asString(""));
            Matcher m = REFRESH_ACTION_RE.matcher(act);
            if (m.matches()) {
                String qKey = m.group(1) != null ? m.group(1) : "q1";
                if (!results.containsKey(qKey)) {
                    throw new LlmException(
                            ErrorCode.INVALID_OUTPUT,
                            "FIX: [UNKNOWN_REFRESH_QUERY " + qKey + "; available: " + String.join(",", results.keySet()) + "]"
                    );
                }
            }
        }

        JsonNode children = node.has("c") ? node.get("c") : node.get("children");
        if (children != null && children.isArray()) {
            for (JsonNode child : children) {
                checkNoLiteralTableAndValidateSkeleton(child, depth + 1, counter, results);
            }
        }
    }

    private static String requireValidQueryKey(JsonNode node, Map<String, SqlResultSet> results) {
        String qKey = node.path("q").asString("");
        if (!QUERY_ID_RE.matcher(qKey).matches() || !results.containsKey(qKey)) {
            String avail = results.isEmpty() ? "none" : String.join(",", results.keySet());
            throw new LlmException(
                    ErrorCode.INVALID_OUTPUT,
                    "FIX: [UNKNOWN_QUERY_KEY " + qKey + "; available: " + avail + "]"
            );
        }
        return qKey;
    }

    private static void validateValSlot(JsonNode node, SqlResultSet rs) {
        String col = node.path("col").asString("");
        if (col.isBlank()) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [VAL_SLOT_MISSING_COL]");
        }
        boolean colExists = rs.columns().stream().anyMatch(c -> c.name().equalsIgnoreCase(col));
        if (!colExists) {
            String availCols = rs.columns().stream().map(ColumnMeta::name).reduce((a, b) -> a + "," + b).orElse("none");
            throw new LlmException(
                    ErrorCode.INVALID_OUTPUT,
                    "FIX: [UNKNOWN_COL '" + col + "' on " + node.path("q").asString("") + "; available: " + availCols + "]"
            );
        }
        if (node.has("row")) {
            JsonNode rowNode = node.get("row");
            if (!rowNode.isInt() || rowNode.asInt() < 0) {
                throw new LlmException(ErrorCode.INVALID_OUTPUT, "FIX: [INVALID_VAL_ROW]");
            }
        }
    }

    private static ObjectNode hydrateNode(
            ObjectNode node,
            Map<String, SqlResultSet> results,
            ObjectMapper objectMapper,
            SqlViewAssembler assembler,
            int perTableBudget,
            Map<String, Integer> tblSlotIndexByQuery
    ) {
        String type = node.path("t").asString("");
        if ("tbl".equals(type)) {
            String qKey = node.path("q").asString("");
            int idx = tblSlotIndexByQuery.merge(qKey, 1, Integer::sum);
            String nodeId = idx == 1 ? "sql_tbl_" + qKey : "sql_tbl_" + qKey + "_" + idx;
            BoundedTablePayload bounded = assembler.buildBoundedTable(results.get(qKey), perTableBudget);
            ObjectNode hydratedTbl = assembler.toCompactTableNode(bounded, nodeId);
            String ly = node.path("ly").asString(node.path("layout").asString(""));
            if ("c".equals(ly) || "cards".equals(ly)) {
                hydratedTbl.put("ly", "c");
            }
            return hydratedTbl;
        }

        if ("val".equals(type)) {
            String qKey = node.path("q").asString("");
            String colName = node.path("col").asString("");
            int rowIdx = node.path("row").asInt(0);
            String variant = node.path("vr").asString("b");
            if (!Set.of("t", "b", "c").contains(variant)) {
                variant = "b";
            }
            String resolvedText = resolveCellDisplay(results.get(qKey), colName, rowIdx);
            ObjectNode txt = objectMapper.createObjectNode();
            txt.put("t", "txt");
            if (!"b".equals(variant)) {
                txt.put("vr", variant);
            }
            txt.put("x", resolvedText);
            return txt;
        }

        if (node.has("c") && node.get("c").isArray()) {
            ArrayNode nextChildren = objectMapper.createArrayNode();
            for (JsonNode child : node.get("c")) {
                if (child.isObject()) {
                    nextChildren.add(hydrateNode(
                            (ObjectNode) child,
                            results,
                            objectMapper,
                            assembler,
                            perTableBudget,
                            tblSlotIndexByQuery
                    ));
                }
            }
            node.set("c", nextChildren);
        }
        return node;
    }

    private static String resolveCellDisplay(SqlResultSet rs, String colName, int rowIdx) {
        int colIdx = -1;
        List<ColumnMeta> cols = rs.columns();
        for (int i = 0; i < cols.size(); i++) {
            if (cols.get(i).name().equalsIgnoreCase(colName)) {
                colIdx = i;
                break;
            }
        }
        if (colIdx < 0 || rowIdx < 0 || rowIdx >= rs.rows().size()) {
            return "—";
        }
        Object raw = rs.rows().get(rowIdx).get(colIdx);
        return raw == null ? "—" : raw.toString();
    }

    private static final class Counter {
        int nodes = 0;
        int tableSlots = 0;
        int valSlots = 0;
    }
}
