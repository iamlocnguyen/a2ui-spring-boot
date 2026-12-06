package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.entity.ChatConstraints;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lexical validator for server-owned single-statement DML write templates (INSERT, UPDATE, DELETE).
 */
public final class SqlWriteGuard {

    public enum WriteKind {
        INSERT,
        UPDATE,
        DELETE
    }

    public record ValidatedWrite(
            WriteKind kind,
            String targetTable,
            String normalizedSql,
            List<String> paramNames
    ) {
    }

    private static final Pattern INSERT_TARGET_RE = Pattern.compile(
            "^INSERT\\s+INTO\\s+([a-z][a-z0-9_]{0,62})(?:\\s*\\(([^)]+)\\))?\\s+VALUES\\s*\\(",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern UPDATE_TARGET_RE = Pattern.compile(
            "^UPDATE\\s+([a-z][a-z0-9_]{0,62})\\s+SET\\s+",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DELETE_TARGET_RE = Pattern.compile(
            "^DELETE\\s+FROM\\s+([a-z][a-z0-9_]{0,62})(?:\\s+|$)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FORBIDDEN_KEYWORD_RE = Pattern.compile(
            "\\b(DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|COPY|VACUUM|ANALYZE|EXECUTE|CALL|PREPARE|DEALLOCATE|LOCK|LISTEN|NOTIFY|DO|RETURNING)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SYSTEM_SCHEMA_RE = Pattern.compile(
            "\\b(pg_[a-z0-9_]*|information_schema)\\b",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern DOLLAR_QUOTE_RE = Pattern.compile("\\$[a-zA-Z0-9_]*\\$");
    private static final Pattern WHERE_RE = Pattern.compile("\\bWHERE\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAUTOLOGY_WHERE_RE = Pattern.compile(
            "\\bWHERE\\s+(?:1\\s*=\\s*1|0\\s*=\\s*0|TRUE|NOT\\s+FALSE|'[^']*'\\s*=\\s*'[^']*')\\s*$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PARAM_RE = Pattern.compile("(?<!:):([a-z][a-z0-9_]{0,31})\\b");

    private SqlWriteGuard() {
    }

    public static ValidatedWrite validateWriteDml(String rawSql, SchemaSnapshot schema) {
        if (rawSql == null || rawSql.isBlank() || rawSql.contains("\u0000")) {
            throw new InvalidSqlQueryException("Write SQL must not be blank or contain null characters");
        }
        String trimmed = rawSql.strip();
        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).stripTrailing();
        }
        if (trimmed.isEmpty() || trimmed.length() > ChatConstraints.MAX_CONTENT_LENGTH) {
            throw new InvalidSqlQueryException("Write SQL is empty or exceeds max length");
        }
        if (DOLLAR_QUOTE_RE.matcher(trimmed).find()) {
            throw new InvalidSqlQueryException("Dollar-quoted strings are not allowed in write SQL");
        }

        String strippedLiterals = stripSingleQuotedLiteralsAndCheckComments(trimmed);
        if (strippedLiterals.contains(";")) {
            throw new InvalidSqlQueryException("Multiple SQL statements are not allowed");
        }
        if (FORBIDDEN_KEYWORD_RE.matcher(strippedLiterals).find()) {
            throw new InvalidSqlQueryException("Forbidden DDL or administrative keyword in write SQL");
        }
        if (SYSTEM_SCHEMA_RE.matcher(strippedLiterals).find()) {
            throw new InvalidSqlQueryException("System catalogs are not accessible in write SQL");
        }

        WriteKind kind;
        String targetTable;
        String insertColumnList = null;
        Matcher ins = INSERT_TARGET_RE.matcher(strippedLiterals);
        Matcher upd = UPDATE_TARGET_RE.matcher(strippedLiterals);
        Matcher del = DELETE_TARGET_RE.matcher(strippedLiterals);

        if (ins.find()) {
            kind = WriteKind.INSERT;
            targetTable = ins.group(1).toLowerCase(Locale.ROOT);
            insertColumnList = ins.group(2);
        } else if (upd.find()) {
            kind = WriteKind.UPDATE;
            targetTable = upd.group(1).toLowerCase(Locale.ROOT);
        } else if (del.find()) {
            kind = WriteKind.DELETE;
            targetTable = del.group(1).toLowerCase(Locale.ROOT);
        } else {
            throw new InvalidSqlQueryException("Only single-statement INSERT INTO ... VALUES, UPDATE ... SET ... WHERE, or DELETE FROM ... WHERE are allowed");
        }

        if (kind == WriteKind.UPDATE || kind == WriteKind.DELETE) {
            if (!WHERE_RE.matcher(strippedLiterals).find()) {
                throw new InvalidSqlQueryException(kind + " must include a WHERE clause");
            }
            if (TAUTOLOGY_WHERE_RE.matcher(strippedLiterals).find()) {
                throw new InvalidSqlQueryException(kind + " WHERE clause must not be a tautology");
            }
        }

        if (schema != null && !schema.isEmpty()) {
            SchemaSnapshot.TableInfo tableInfo = schema.tables().stream()
                    .filter(t -> t.name().equalsIgnoreCase(targetTable))
                    .findFirst()
                    .orElseThrow(() -> new InvalidSqlQueryException(
                            "Target table '" + targetTable + "' is not in the active database schema"
                    ));
            if (kind == WriteKind.INSERT) {
                validateInsertRequiredColumns(tableInfo, insertColumnList);
            }
        }

        Set<String> params = new LinkedHashSet<>();
        Matcher paramMatcher = PARAM_RE.matcher(strippedLiterals);
        while (paramMatcher.find()) {
            params.add(paramMatcher.group(1));
        }
        return new ValidatedWrite(kind, targetTable, trimmed, new ArrayList<>(params));
    }

    private static void validateInsertRequiredColumns(
            SchemaSnapshot.TableInfo tableInfo,
            String insertColumnList
    ) {
        if (insertColumnList == null || insertColumnList.isBlank()) {
            throw new InvalidSqlQueryException(
                    "INSERT into '" + tableInfo.name() + "' must specify an explicit column list"
            );
        }
        Set<String> provided = new LinkedHashSet<>();
        for (String rawCol : insertColumnList.split(",")) {
            String cleaned = rawCol.strip().replace("\"", "").toLowerCase(Locale.ROOT);
            if (!cleaned.isEmpty()) {
                provided.add(cleaned);
            }
        }
        List<String> missing = new ArrayList<>();
        for (SchemaSnapshot.ColumnInfo col : tableInfo.columns()) {
            if (!col.nullable() && !col.hasDefault()) {
                String colLower = col.name().toLowerCase(Locale.ROOT);
                if (!provided.contains(colLower)) {
                    missing.add(col.name());
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new InvalidSqlQueryException(
                    "INSERT into '" + tableInfo.name() + "' is missing required NOT NULL column(s): "
                            + String.join(", ", missing)
                            + " — include them as :param_name or sensible literal defaults"
            );
        }
    }

    private static String stripSingleQuotedLiteralsAndCheckComments(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        boolean inString = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = (i + 1 < sql.length()) ? sql.charAt(i + 1) : '\0';
            if (!inString) {
                if (c == '-' && next == '-') {
                    throw new InvalidSqlQueryException("SQL line comments (--) are not allowed");
                }
                if (c == '/' && next == '*') {
                    throw new InvalidSqlQueryException("SQL block comments (/* */) are not allowed");
                }
                if (c == '\'') {
                    inString = true;
                    out.append("' '");
                    continue;
                }
                out.append(c);
            } else {
                if (c == '\'' && next == '\'') {
                    i++;
                } else if (c == '\'') {
                    inString = false;
                }
            }
        }
        if (inString) {
            throw new InvalidSqlQueryException("Unterminated string literal in write SQL");
        }
        return out.toString();
    }
}
