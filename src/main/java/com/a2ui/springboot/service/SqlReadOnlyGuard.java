package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.SqlConstraints;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Lexical validator ensuring user/LLM-supplied SQL is a single read-only SELECT or WITH query.
 */
public final class SqlReadOnlyGuard {

    private static final Set<String> FORBIDDEN_KEYWORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT",
            "DROP", "ALTER", "CREATE", "TRUNCATE", "RENAME",
            "GRANT", "REVOKE", "COPY", "CALL", "DO",
            "EXECUTE", "PREPARE", "DEALLOCATE",
            "SET", "RESET", "SHOW", "LOCK",
            "VACUUM", "ANALYZE", "CLUSTER", "REINDEX",
            "LISTEN", "NOTIFY", "UNLISTEN",
            "BEGIN", "START", "COMMIT", "ROLLBACK", "SAVEPOINT", "RELEASE",
            "EXPLAIN", "IMPORT", "REFRESH", "COMMENT", "SECURITY", "OWNER",
            "DISCARD", "CHECKPOINT", "INTO"
    );

    private static final Set<String> FORBIDDEN_IDENTIFIERS = Set.of(
            "PG_SLEEP", "PG_SLEEP_FOR", "PG_SLEEP_UNTIL",
            "PG_READ_FILE", "PG_READ_BINARY_FILE", "PG_LS_DIR", "PG_STAT_FILE",
            "PG_TERMINATE_BACKEND", "PG_CANCEL_BACKEND", "PG_RELOAD_CONF", "PG_ROTATE_LOGFILE",
            "PG_ADVISORY_LOCK", "PG_TRY_ADVISORY_LOCK",
            "LO_IMPORT", "LO_EXPORT", "LO_GET", "LO_PUT",
            "DBLINK", "DBLINK_EXEC", "DBLINK_CONNECT",
            "INET_SERVER_ADDR", "INET_CLIENT_ADDR",
            "CURRENT_SETTING", "SET_CONFIG", "QUERY_TO_XML", "TXID_CURRENT",
            "PG_SHADOW", "PG_AUTHID", "PG_ROLES", "PG_USER", "PG_USER_MAPPING",
            "PG_STAT_ACTIVITY", "PG_SETTINGS", "PG_TABLESPACE",
            "PG_CATALOG", "INFORMATION_SCHEMA"
    );

    private SqlReadOnlyGuard() {
    }

    public static String validateReadOnlySelect(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            throw new InvalidSqlQueryException("SQL query must not be blank");
        }
        if (rawSql.contains("\u0000")) {
            throw new InvalidSqlQueryException("SQL query must not contain null characters");
        }
        String trimmed = rawSql.strip();
        if (trimmed.length() > SqlConstraints.MAX_SQL_LENGTH) {
            throw new InvalidSqlQueryException(
                    "SQL query exceeds max length of " + SqlConstraints.MAX_SQL_LENGTH + " characters"
            );
        }

        List<SqlToken> tokens = tokenizeAndRejectUnsafeConstructs(trimmed);
        if (tokens.isEmpty()) {
            throw new InvalidSqlQueryException("SQL query must not be empty");
        }

        String normalized = stripOptionalTrailingSemicolon(trimmed);
        String first = tokens.get(0).text();
        if (!"SELECT".equals(first) && !"WITH".equals(first)) {
            throw new InvalidSqlQueryException("Only read-only SELECT or WITH queries are allowed");
        }

        boolean sawTopLevelSelect = "SELECT".equals(first);
        for (SqlToken token : tokens) {
            if ("SELECT".equals(token.text()) && token.parenDepth() == 0) {
                sawTopLevelSelect = true;
            }
            if (FORBIDDEN_KEYWORDS.contains(token.text())) {
                throw new InvalidSqlQueryException("Disallowed SQL keyword: " + token.text());
            }
            if (FORBIDDEN_IDENTIFIERS.contains(token.text())) {
                throw new InvalidSqlQueryException(
                        "Access to restricted system function or catalog is disallowed: " + token.text()
                );
            }
        }
        if (!sawTopLevelSelect) {
            throw new InvalidSqlQueryException("WITH query must contain a top-level SELECT statement");
        }

        return normalized;
    }

    private record SqlToken(String text, int parenDepth) {
    }

    private static String stripOptionalTrailingSemicolon(String sql) {
        if (sql.endsWith(";")) {
            String without = sql.substring(0, sql.length() - 1).strip();
            if (without.isEmpty()) {
                throw new InvalidSqlQueryException("SQL query must not be empty");
            }
            return without;
        }
        return sql;
    }

    private static List<SqlToken> tokenizeAndRejectUnsafeConstructs(String sql) {
        List<SqlToken> tokens = new ArrayList<>();
        int len = sql.length();
        boolean sawSemicolon = false;
        int parenDepth = 0;
        int i = 0;

        while (i < len) {
            char ch = sql.charAt(i);
            if (Character.isWhitespace(ch)) {
                i++;
                continue;
            }
            if (sawSemicolon) {
                throw new InvalidSqlQueryException("Multiple SQL statements are not allowed");
            }

            if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                throw new InvalidSqlQueryException("SQL line comments (--) are not allowed");
            }
            if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                throw new InvalidSqlQueryException("SQL block comments (/* */) are not allowed");
            }

            if (ch == '\'') {
                i = scanSingleQuoted(sql, i);
                continue;
            }
            if (ch == '"') {
                String ident = scanDoubleQuoted(sql, i);
                String upperIdent = ident.toUpperCase(Locale.ROOT);
                if (FORBIDDEN_IDENTIFIERS.contains(upperIdent)) {
                    throw new InvalidSqlQueryException(
                            "Access to restricted system function or catalog is disallowed: " + upperIdent
                    );
                }
                i = advancePastDoubleQuoted(sql, i);
                continue;
            }
            if (ch == '$') {
                throw new InvalidSqlQueryException("Dollar-quoted strings or positional parameters are not allowed");
            }
            if (ch == '(') {
                parenDepth++;
                i++;
                continue;
            }
            if (ch == ')') {
                if (parenDepth > 0) {
                    parenDepth--;
                }
                i++;
                continue;
            }
            if (ch == ';') {
                sawSemicolon = true;
                i++;
                continue;
            }

            if (isWordStart(ch)) {
                int start = i;
                i++;
                while (i < len && isWordPart(sql.charAt(i))) {
                    i++;
                }
                tokens.add(new SqlToken(sql.substring(start, i).toUpperCase(Locale.ROOT), parenDepth));
                continue;
            }

            i++;
        }

        return tokens;
    }

    private static int scanSingleQuoted(String sql, int start) {
        int len = sql.length();
        int i = start + 1;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '\'') {
                if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        throw new InvalidSqlQueryException("Unterminated string literal in SQL query");
    }

    private static String scanDoubleQuoted(String sql, int start) {
        StringBuilder sb = new StringBuilder();
        int len = sql.length();
        int i = start + 1;
        while (i < len) {
            char c = sql.charAt(i);
            if (c == '"') {
                if (i + 1 < len && sql.charAt(i + 1) == '"') {
                    sb.append('"');
                    i += 2;
                    continue;
                }
                return sb.toString();
            }
            sb.append(c);
            i++;
        }
        throw new InvalidSqlQueryException("Unterminated quoted identifier in SQL query");
    }

    private static int advancePastDoubleQuoted(String sql, int start) {
        int len = sql.length();
        int i = start + 1;
        while (i < len) {
            if (sql.charAt(i) == '"') {
                if (i + 1 < len && sql.charAt(i + 1) == '"') {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return len;
    }

    private static boolean isWordStart(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
    }

    private static boolean isWordPart(char c) {
        return isWordStart(c) || (c >= '0' && c <= '9') || c == '$';
    }
}
