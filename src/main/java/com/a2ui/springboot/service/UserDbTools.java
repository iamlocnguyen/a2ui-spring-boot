package com.a2ui.springboot.service;

import com.a2ui.springboot.exception.InvalidInputException;
import com.a2ui.springboot.service.UserDbService.DatabaseSummary;
import com.a2ui.springboot.service.UserDbService.ExecuteResult;
import com.a2ui.springboot.service.UserDbService.QueryResult;
import com.a2ui.springboot.service.UserDbService.SchemaInfo;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Spring AI {@link Tool} callbacks exposing schema inspection, {@code SELECT} queries, and
 * flexible DDL/DML SQL execution over the three isolated user business databases ({@code retail},
 * {@code hr}, {@code clinic}) to Google Gemini.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UserDbTools {

    /** ToolContext key used to correlate recorded queries back to the active session turn. */
    public static final String SESSION_ID_CONTEXT_KEY = "sessionId";

    private final UserDbService userDbService;

    /**
     * Tool result returned to Gemini for {@code queryDatabase} calls.
     */
    public record ToolQueryResponse(
            boolean ok,
            String dbKey,
            int rowCount,
            boolean truncated,
            List<Map<String, Object>> rows,
            String error) {
    }

    /**
     * Tool result returned to Gemini for {@code describeDatabase} calls.
     */
    public record ToolSchemaResponse(
            boolean ok,
            SchemaInfo schema,
            String error) {
    }

    /**
     * Lists all available user business databases and their domains.
     *
     * @return list of {@link DatabaseSummary}
     */
    @Tool(description = "List all available user business databases (retail, hr, clinic) and their table summaries.")
    public List<DatabaseSummary> listDatabases() {
        log.debug("Tool listDatabases invoked");
        return userDbService.listDatabases();
    }

    /**
     * Inspects public tables and column definitions for a specific user business database.
     *
     * @param dbKey target database key: {@code retail}, {@code hr}, or {@code clinic}
     * @return {@link ToolSchemaResponse} with columns/types or a safe error message
     */
    @Tool(description = "Inspect table names, columns, data types, nullability, and defaults for a database key (retail, hr, or clinic).")
    public ToolSchemaResponse describeDatabase(
            @ToolParam(description = "Target database key: retail, hr, or clinic") String dbKey) {
        log.info("Tool describeDatabase invoked dbKey={}", dbKey);
        try {
            SchemaInfo schema = userDbService.describeDatabase(dbKey);
            return new ToolSchemaResponse(true, schema, null);
        } catch (InvalidInputException | DataAccessException ex) {
            return new ToolSchemaResponse(false, null, safeToolError(ex));
        }
    }

    /**
     * Executes a PostgreSQL {@code SELECT} query on {@code retail}, {@code hr}, or {@code clinic},
     * returning up to 50 rows and recording the query for live UI template saving.
     *
     * @param dbKey target database key ({@code retail}, {@code hr}, or {@code clinic})
     * @param sql PostgreSQL {@code SELECT} or {@code WITH ... SELECT} query
     * @param toolContext Spring AI tool execution context carrying {@code sessionId}
     * @return {@link ToolQueryResponse} with rows or a concise error description
     */
    @Tool(description = "Execute a PostgreSQL SELECT query (max 50 rows) on retail, hr, or clinic. Always inspect schema with describeDatabase first if unsure of table or column names.")
    public ToolQueryResponse queryDatabase(
            @ToolParam(description = "Target database key: retail, hr, or clinic") String dbKey,
            @ToolParam(description = "PostgreSQL SELECT query") String sql,
            ToolContext toolContext) {
        log.info("Tool queryDatabase invoked dbKey={}", dbKey);
        try {
            String validDbKey = userDbService.requireValidDbKey(dbKey);
            String cleanSql = userDbService.requireCleanSql(sql);
            QueryResult result = userDbService.executeSelect(validDbKey, cleanSql);
            UUID sessionId = extractSessionId(toolContext);
            userDbService.recordSessionQuery(sessionId, validDbKey, cleanSql);
            return new ToolQueryResponse(
                    true, result.dbKey(), result.rowCount(), result.truncated(), result.rows(), null);
        } catch (InvalidInputException | DataAccessException ex) {
            log.warn("Tool queryDatabase failed dbKey={}: {}", dbKey, safeToolError(ex));
            return new ToolQueryResponse(false, dbKey, 0, false, List.of(), safeToolError(ex));
        }
    }

    /**
     * Executes a DDL or DML PostgreSQL statement (such as {@code CREATE TABLE}, {@code ALTER TABLE},
     * {@code INSERT}, {@code UPDATE}, or {@code DELETE}) on {@code retail}, {@code hr}, or
     * {@code clinic}.
     *
     * @param dbKey target database key ({@code retail}, {@code hr}, or {@code clinic})
     * @param sql PostgreSQL DDL or DML statement
     * @return {@link ExecuteResult} with status, affected rows, or friendly error
     */
    @Tool(description = "Execute a DDL or DML PostgreSQL statement (CREATE TABLE, ALTER TABLE, INSERT, UPDATE, DELETE) on retail, hr, or clinic when the user asks to create tables, add/modify columns, or update records.")
    public ExecuteResult executeSql(
            @ToolParam(description = "Target database key: retail, hr, or clinic") String dbKey,
            @ToolParam(description = "PostgreSQL DDL or DML SQL statement") String sql) {
        log.info("Tool executeSql invoked dbKey={}", dbKey);
        try {
            return userDbService.executeStatement(dbKey, sql);
        } catch (InvalidInputException ex) {
            log.warn("Tool executeSql rejected dbKey={}: {}", dbKey, ex.getMessage());
            return new ExecuteResult(false, dbKey, 0, ex.getMessage());
        }
    }

    private static UUID extractSessionId(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return null;
        }
        Object raw = toolContext.getContext().get(SESSION_ID_CONTEXT_KEY);
        if (raw instanceof UUID uuid) {
            return uuid;
        }
        if (raw instanceof String str && !str.isBlank()) {
            try {
                return UUID.fromString(str);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String safeToolError(Exception ex) {
        if (ex instanceof InvalidInputException) {
            return ex.getMessage();
        }
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) {
            return "Lỗi thực thi truy vấn SQL";
        }
        int pgIdx = msg.indexOf("ERROR:");
        if (pgIdx >= 0) {
            String trimmed = msg.substring(pgIdx).strip();
            return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
        }
        return "Câu lệnh SQL không hợp lệ hoặc không thể thực thi trên cơ sở dữ liệu.";
    }
}
