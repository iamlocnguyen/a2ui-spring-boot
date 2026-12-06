package com.a2ui.springboot.dto;

import java.time.Instant;
import java.util.List;

/**
 * Immutable snapshot of live database tables, columns, and foreign keys for LLM grounding.
 */
public record SchemaSnapshot(
        List<TableInfo> tables,
        Instant capturedAt
) {
    public SchemaSnapshot {
        tables = tables == null ? List.of() : List.copyOf(tables);
    }

    public boolean isEmpty() {
        return tables.isEmpty();
    }

    public record TableInfo(
            String name,
            List<ColumnInfo> columns,
            int fkDegree
    ) {
        public TableInfo {
            columns = columns == null ? List.of() : List.copyOf(columns);
        }
    }

    public record ColumnInfo(
            String name,
            String compactType,
            boolean nullable,
            String fkTarget,
            boolean hasDefault
    ) {
        public ColumnInfo(String name, String compactType, boolean nullable, String fkTarget) {
            this(name, compactType, nullable, fkTarget, false);
        }
    }
}
