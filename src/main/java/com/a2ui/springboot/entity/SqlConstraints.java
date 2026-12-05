package com.a2ui.springboot.entity;

/**
 * Hard safety and payload bounds for read-only SQL-to-UI execution.
 */
public final class SqlConstraints {

    public static final int MAX_SQL_LENGTH = ChatConstraints.MAX_CONTENT_LENGTH;
    public static final int MAX_ROWS = 50;
    public static final int MAX_COLS = 12;
    public static final int MAX_CELL_CHARS = 120;
    public static final int MAX_COL_NAME_CHARS = 40;
    public static final int TABLE_BYTE_BUDGET = 12 * 1024;
    public static final int STATEMENT_TIMEOUT_MS = 3000;
    public static final int LOCK_TIMEOUT_MS = 1000;

    private SqlConstraints() {
    }
}
