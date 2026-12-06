package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.SqlConstraints;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Registers the server-backed Table framework component for rendering arbitrary SQL result sets.
 */
@Component
public class SqlComponentProvider implements A2uiComponentProvider {

    @Override
    public List<A2uiComponentSpec> components() {
        return List.of(
                new A2uiComponentSpec(
                        "Table",
                        "tbl",
                        "Dynamic tabular data view for SQL query results",
                        false,
                        ChildPolicy.NONE,
                        0,
                        InputKind.NONE,
                        false,
                        true,
                        A2uiComponentSpec.propMap(
                                A2uiPropSpec.tableColumns("columns", SqlConstraints.MAX_COLS, SqlConstraints.MAX_COL_NAME_CHARS)
                                        .withAlias("cols"),
                                A2uiPropSpec.tableRows("rows", SqlConstraints.MAX_ROWS, SqlConstraints.MAX_CELL_CHARS)
                                        .withAlias("rw"),
                                A2uiPropSpec.bool("truncated", false).withAlias("tr"),
                                A2uiPropSpec.integer("hiddenCols", 0, 1000, 0).withAlias("hc"),
                                A2uiPropSpec.integer("elapsedMs", 0, 600000, 0).withAlias("ms"),
                                A2uiPropSpec.enumOf("layout", "table", "table", "cards")
                                        .withAlias("ly")
                                        .withEnumAliases(Map.of("table", "t", "cards", "c"))
                        ),
                        props -> {
                            JsonNode cols = props.get("columns");
                            JsonNode rows = props.get("rows");
                            if (cols == null || !cols.isArray() || rows == null || !rows.isArray()) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Table requires columns and rows arrays");
                            }
                            int colCount = cols.size();
                            for (JsonNode row : rows) {
                                if (!row.isArray() || row.size() != colCount) {
                                    throw new LlmException(
                                            ErrorCode.INVALID_OUTPUT,
                                            "Each Table row length must match columns count (" + colCount + ")"
                                    );
                                }
                            }
                        }
                )
        );
    }
}
