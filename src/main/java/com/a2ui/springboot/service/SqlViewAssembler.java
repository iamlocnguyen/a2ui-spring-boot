package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.entity.SqlConstraints;
import com.a2ui.springboot.service.SqlExecutionService.ColumnMeta;
import com.a2ui.springboot.service.SqlExecutionService.SqlResultSet;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Converts bounded SQL result sets into validated compact v:1 A2UI surfaces and patch nodes.
 */
@Service
public class SqlViewAssembler {

    public static final String DEFAULT_TITLE = "Kết quả truy vấn SQL";
    public static final String TABLE_NODE_ID = "sql_tbl";
    public static final String META_NODE_ID = "sql_meta";
    public static final String REFRESH_ACTION = "sql_refresh";

    public record AssembledSqlSurface(
            String title,
            String compactJson,
            String canonicalDocJson,
            JsonNode compactNode
    ) {
    }

    public record BoundedTablePayload(
            ArrayNode columnsArray,
            ArrayNode rowsArray,
            boolean truncated,
            int hiddenCols,
            int elapsedMs
    ) {
    }

    private final A2uiValidator validator;
    private final ObjectMapper objectMapper;

    public SqlViewAssembler(A2uiValidator validator, ObjectMapper objectMapper) {
        this.validator = validator;
        this.objectMapper = objectMapper;
    }

    public AssembledSqlSurface assemble(SqlResultSet rs, String rawTitle) {
        String title = resolveTitle(rawTitle);
        BoundedTablePayload table = buildBoundedTable(rs);

        ObjectNode canonicalDoc = objectMapper.createObjectNode();
        canonicalDoc.put("version", A2uiValidator.VERSION);

        ObjectNode root = objectMapper.createObjectNode();
        root.put("type", "Column");
        root.put("id", "sql_root");
        root.put("gap", "md");

        ArrayNode children = objectMapper.createArrayNode();

        ObjectNode titleNode = objectMapper.createObjectNode();
        titleNode.put("type", "Text");
        titleNode.put("id", "sql_title");
        titleNode.put("variant", "title");
        titleNode.put("text", title);
        children.add(titleNode);

        ObjectNode metaNode = objectMapper.createObjectNode();
        metaNode.put("type", "Badge");
        metaNode.put("id", META_NODE_ID);
        metaNode.put("label", formatMetaLabel(table));
        metaNode.put("tone", table.truncated() || table.hiddenCols() > 0 ? "warning" : "success");
        children.add(metaNode);

        children.add(toCanonicalTableNode(table));

        ObjectNode actionsRow = objectMapper.createObjectNode();
        actionsRow.put("type", "Row");
        actionsRow.put("id", "sql_actions");
        actionsRow.put("gap", "sm");
        ArrayNode rowChildren = objectMapper.createArrayNode();
        ObjectNode refreshBtn = objectMapper.createObjectNode();
        refreshBtn.put("type", "Button");
        refreshBtn.put("id", "sql_refresh");
        refreshBtn.put("label", "Làm mới");
        refreshBtn.put("action", REFRESH_ACTION);
        rowChildren.add(refreshBtn);
        actionsRow.set("children", rowChildren);
        children.add(actionsRow);

        root.set("children", children);
        canonicalDoc.set("root", root);

        String canonicalDocJson = validator.validateAndCanonicalize(canonicalDoc);
        String compactJson = validator.validateAndCompact(canonicalDoc);
        JsonNode compactNode = objectMapper.readTree(compactJson);
        return new AssembledSqlSurface(title, compactJson, canonicalDocJson, compactNode);
    }

    public List<ObjectNode> buildRefreshUiPatch(SqlResultSet rs) {
        return buildRefreshUiPatch(rs, List.of(TABLE_NODE_ID), META_NODE_ID);
    }

    public List<ObjectNode> buildRefreshUiPatch(
            SqlResultSet rs,
            List<String> tableNodeIds,
            String metaNodeId
    ) {
        int budget = Math.max(3 * 1024, SqlConstraints.TABLE_BYTE_BUDGET / Math.max(1, tableNodeIds.size()));
        BoundedTablePayload table = buildBoundedTable(rs, budget);

        List<ObjectNode> ops = new java.util.ArrayList<>();
        for (String tableId : tableNodeIds) {
            ObjectNode replaceTable = objectMapper.createObjectNode();
            replaceTable.put("op", "replaceNode");
            replaceTable.put("id", tableId);
            replaceTable.set("node", toCompactTableNode(table, tableId));
            ops.add(replaceTable);
        }

        if (metaNodeId != null && !metaNodeId.isBlank()) {
            ObjectNode updateMeta = objectMapper.createObjectNode();
            updateMeta.put("op", "updateProps");
            updateMeta.put("id", metaNodeId);
            ObjectNode metaProps = objectMapper.createObjectNode();
            metaProps.put("l", formatMetaLabel(table));
            metaProps.put("tn", table.truncated() || table.hiddenCols() > 0 ? "w" : "s");
            updateMeta.set("props", metaProps);
            ops.add(updateMeta);
        }

        return List.copyOf(ops);
    }

    public BoundedTablePayload buildBoundedTable(SqlResultSet rs) {
        return buildBoundedTable(rs, SqlConstraints.TABLE_BYTE_BUDGET);
    }

    public BoundedTablePayload buildBoundedTable(SqlResultSet rs, int byteBudget) {
        int effectiveBudget = Math.max(1024, Math.min(byteBudget, SqlConstraints.TABLE_BYTE_BUDGET));
        ArrayNode colsArr = objectMapper.createArrayNode();
        List<ColumnMeta> cols = rs.columns();
        if (cols.isEmpty()) {
            ArrayNode fallbackCol = objectMapper.createArrayNode();
            fallbackCol.add("result");
            fallbackCol.add("s");
            colsArr.add(fallbackCol);
        } else {
            for (ColumnMeta col : cols) {
                ArrayNode pair = objectMapper.createArrayNode();
                pair.add(col.name());
                pair.add(col.typeHint());
                colsArr.add(pair);
            }
        }

        int colBytes = objectMapper.writeValueAsString(colsArr).getBytes(StandardCharsets.UTF_8).length;
        int usedBytes = colBytes + 96;
        boolean truncated = rs.hasMoreRows();
        ArrayNode rowsArr = objectMapper.createArrayNode();

        for (List<Object> row : rs.rows()) {
            if (rowsArr.size() >= SqlConstraints.MAX_ROWS) {
                truncated = true;
                break;
            }
            ArrayNode rowNode = objectMapper.createArrayNode();
            if (cols.isEmpty()) {
                rowNode.addNull();
            } else {
                for (Object cell : row) {
                    if (cell == null) {
                        rowNode.addNull();
                    } else if (cell instanceof Boolean b) {
                        rowNode.add(b);
                    } else if (cell instanceof Integer i) {
                        rowNode.add(i);
                    } else {
                        rowNode.add(cell.toString());
                    }
                }
            }
            int rowBytes = objectMapper.writeValueAsString(rowNode).getBytes(StandardCharsets.UTF_8).length + 1;
            if (usedBytes + rowBytes > effectiveBudget) {
                truncated = true;
                break;
            }
            usedBytes += rowBytes;
            rowsArr.add(rowNode);
        }

        int hiddenCols = Math.max(0, rs.totalColumns() - cols.size());
        int elapsedMs = (int) Math.min(600_000L, Math.max(0L, rs.elapsedMs()));
        return new BoundedTablePayload(colsArr, rowsArr, truncated, hiddenCols, elapsedMs);
    }

    private ObjectNode toCanonicalTableNode(BoundedTablePayload table) {
        ObjectNode tbl = objectMapper.createObjectNode();
        tbl.put("type", "Table");
        tbl.put("id", TABLE_NODE_ID);
        tbl.set("columns", table.columnsArray());
        tbl.set("rows", table.rowsArray());
        tbl.put("truncated", table.truncated());
        tbl.put("hiddenCols", table.hiddenCols());
        tbl.put("elapsedMs", table.elapsedMs());
        return tbl;
    }

    public ObjectNode toCompactTableNode(BoundedTablePayload table) {
        return toCompactTableNode(table, TABLE_NODE_ID);
    }

    public ObjectNode toCompactTableNode(BoundedTablePayload table, String nodeId) {
        ObjectNode tbl = objectMapper.createObjectNode();
        tbl.put("t", "tbl");
        tbl.put("id", nodeId);
        tbl.set("cols", table.columnsArray());
        tbl.set("rw", table.rowsArray());
        if (table.truncated()) {
            tbl.put("tr", true);
        }
        if (table.hiddenCols() > 0) {
            tbl.put("hc", table.hiddenCols());
        }
        if (table.elapsedMs() > 0) {
            tbl.put("ms", table.elapsedMs());
        }
        return tbl;
    }

    static String formatMetaLabel(BoundedTablePayload table) {
        StringBuilder sb = new StringBuilder();
        sb.append(table.rowsArray().size());
        if (table.truncated()) {
            sb.append("+");
        }
        sb.append(" hàng");
        if (table.hiddenCols() > 0) {
            int shown = table.columnsArray().size();
            sb.append(" · ").append(shown).append("/").append(shown + table.hiddenCols()).append(" cột");
        }
        sb.append(" · ").append(table.elapsedMs()).append("ms");
        return sb.toString();
    }

    static String resolveTitle(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return DEFAULT_TITLE;
        }
        String stripped = rawTitle.strip().replace("\u0000", "");
        if (stripped.isEmpty()) {
            return DEFAULT_TITLE;
        }
        return stripped.length() > ChatConstraints.MAX_TITLE_LENGTH
                ? stripped.substring(0, ChatConstraints.MAX_TITLE_LENGTH)
                : stripped;
    }
}
