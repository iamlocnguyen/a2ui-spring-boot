package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.entity.SqlConstraints;
import com.a2ui.springboot.service.SqlWriteGuard.ValidatedWrite;
import com.a2ui.springboot.service.SqlWriteGuard.WriteKind;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes validated read-only SQL queries inside a PostgreSQL READ ONLY transaction with strict bounds.
 */
@Service
public class SqlExecutionService {

    public static final int MAX_WRITE_ROWS = 10;

    public record ColumnMeta(String name, String typeHint) {
        public List<String> pair() {
            return List.of(name, typeHint);
        }
    }

    public record WriteResult(
            WriteKind kind,
            String targetTable,
            int affectedRows,
            long elapsedMs
    ) {
    }

    public record SqlResultSet(
            List<ColumnMeta> columns,
            int totalColumns,
            List<List<Object>> rows,
            boolean hasMoreRows,
            long elapsedMs
    ) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate readOnlyTx;
    private final TransactionTemplate readWriteTx;

    public SqlExecutionService(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = jdbcTemplate;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setReadOnly(true);
        tx.setTimeout((SqlConstraints.STATEMENT_TIMEOUT_MS / 1000) + 2);
        this.readOnlyTx = tx;

        TransactionTemplate rwTx = new TransactionTemplate(transactionManager);
        rwTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        rwTx.setReadOnly(false);
        rwTx.setTimeout((SqlConstraints.STATEMENT_TIMEOUT_MS / 1000) + 2);
        this.readWriteTx = rwTx;
    }

    public SqlResultSet executeReadOnly(String rawSql) {
        return executeReadOnly(rawSql, this.jdbcTemplate, this.readOnlyTx);
    }

    public SqlResultSet executeReadOnly(String rawSql, UserDatabaseRegistry.UserDatabase db) {
        if (db == null) {
            return executeReadOnly(rawSql);
        }
        return executeReadOnly(rawSql, db.jdbcTemplate(), db.readOnlyTx());
    }

    public WriteResult executeWrite(
            String rawSql,
            Map<String, Object> rawParams,
            SchemaSnapshot schema,
            UserDatabaseRegistry.UserDatabase db
    ) {
        ValidatedWrite validated = SqlWriteGuard.validateWriteDml(rawSql, schema);
        Map<String, Object> safeParams = rawParams == null ? Map.of() : rawParams;
        MapSqlParameterSource paramSource = new MapSqlParameterSource();

        for (String paramName : validated.paramNames()) {
            Object rawVal = safeParams.get(paramName);
            if (rawVal == null || (rawVal instanceof String s && s.isBlank())) {
                throw new InvalidUiActionException("Missing required parameter '" + paramName + "'");
            }
            Object coerced = coerceParameterValue(paramName, rawVal, validated.targetTable(), schema);
            paramSource.addValue(paramName, coerced);
        }

        JdbcTemplate targetJdbc = (db != null && db.writeJdbcTemplate() != null)
                ? db.writeJdbcTemplate()
                : this.jdbcTemplate;
        TransactionTemplate targetTx = (db != null && db.readWriteTx() != null)
                ? db.readWriteTx()
                : this.readWriteTx;

        long startNanos = System.nanoTime();
        try {
            Integer affected = targetTx.execute(status -> {
                targetJdbc.execute("SET LOCAL statement_timeout = '" + SqlConstraints.STATEMENT_TIMEOUT_MS + "'");
                targetJdbc.execute("SET LOCAL lock_timeout = '" + SqlConstraints.LOCK_TIMEOUT_MS + "'");
                NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(targetJdbc);
                int count = named.update(validated.normalizedSql(), paramSource);
                if (count > MAX_WRITE_ROWS) {
                    status.setRollbackOnly();
                    throw new InvalidSqlQueryException(
                            "Write affected " + count + " rows (max allowed: " + MAX_WRITE_ROWS + "), rolled back"
                    );
                }
                return count;
            });
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new WriteResult(validated.kind(), validated.targetTable(), affected == null ? 0 : affected, elapsedMs);
        } catch (QueryTimeoutException ex) {
            throw new SqlTimeoutException("SQL write timed out after " + SqlConstraints.STATEMENT_TIMEOUT_MS + "ms");
        } catch (DataAccessException ex) {
            throw mapDataAccessException(ex);
        }
    }

    private static Object coerceParameterValue(
            String paramName,
            Object rawVal,
            String targetTable,
            SchemaSnapshot schema
    ) {
        if (schema == null || schema.isEmpty()) {
            return rawVal;
        }
        String colType = schema.tables().stream()
                .filter(t -> t.name().equalsIgnoreCase(targetTable))
                .flatMap(t -> t.columns().stream())
                .filter(c -> c.name().equalsIgnoreCase(paramName))
                .map(SchemaSnapshot.ColumnInfo::compactType)
                .findFirst()
                .orElse(null);
        if (colType == null) {
            return rawVal;
        }
        String lowerType = colType.toLowerCase(Locale.ROOT);
        String str = rawVal.toString().strip();
        try {
            if (lowerType.equals("int") || lowerType.equals("int4") || lowerType.equals("integer")) {
                return rawVal instanceof Number n ? n.intValue() : Integer.parseInt(str);
            }
            if (lowerType.equals("bigint") || lowerType.equals("int8")) {
                return rawVal instanceof Number n ? n.longValue() : Long.parseLong(str);
            }
            if (lowerType.equals("num") || lowerType.equals("numeric") || lowerType.equals("decimal")) {
                return rawVal instanceof BigDecimal bd ? bd : new BigDecimal(str);
            }
            if (lowerType.equals("bool") || lowerType.equals("boolean")) {
                if (rawVal instanceof Boolean b) {
                    return b;
                }
                if (rawVal instanceof Number n) {
                    return n.intValue() != 0;
                }
                if ("true".equalsIgnoreCase(str) || "1".equals(str) || "yes".equalsIgnoreCase(str)) {
                    return Boolean.TRUE;
                }
                if ("false".equalsIgnoreCase(str) || "0".equals(str) || "no".equalsIgnoreCase(str)) {
                    return Boolean.FALSE;
                }
                throw new IllegalArgumentException("Expected boolean");
            }
            if (lowerType.equals("date")) {
                return java.sql.Date.valueOf(LocalDate.parse(str));
            }
            if (lowerType.equals("ts") || lowerType.equals("tstz") || lowerType.contains("timestamp")) {
                Instant inst = str.length() == 10
                        ? LocalDate.parse(str).atStartOfDay().toInstant(ZoneOffset.UTC)
                        : Instant.parse(str);
                return Timestamp.from(inst);
            }
        } catch (Exception ex) {
            throw new InvalidUiActionException("Invalid " + colType + " value for parameter '" + paramName + "'");
        }
        return rawVal;
    }

    private SqlResultSet executeReadOnly(String rawSql, JdbcTemplate targetJdbc, TransactionTemplate targetTx) {
        String normalizedSql = SqlReadOnlyGuard.validateReadOnlySelect(rawSql);
        long startNanos = System.nanoTime();
        try {
            SqlResultSet result = targetTx.execute(status -> runInsideReadOnlyTx(targetJdbc, normalizedSql, startNanos));
            if (result == null) {
                throw new InvalidSqlQueryException("SQL query returned no result metadata");
            }
            return result;
        } catch (QueryTimeoutException ex) {
            throw new SqlTimeoutException("SQL query timed out after " + SqlConstraints.STATEMENT_TIMEOUT_MS + "ms");
        } catch (DataAccessException ex) {
            throw mapDataAccessException(ex);
        }
    }

    private SqlResultSet runInsideReadOnlyTx(JdbcTemplate targetJdbc, String normalizedSql, long startNanos) {
        targetJdbc.execute("SET LOCAL TRANSACTION READ ONLY");
        targetJdbc.execute("SET LOCAL statement_timeout = '" + SqlConstraints.STATEMENT_TIMEOUT_MS + "'");
        targetJdbc.execute("SET LOCAL lock_timeout = '" + SqlConstraints.LOCK_TIMEOUT_MS + "'");

        JdbcTemplate bounded = new JdbcTemplate(targetJdbc.getDataSource());
        bounded.setMaxRows(SqlConstraints.MAX_ROWS + 1);
        bounded.setQueryTimeout(Math.max(1, SqlConstraints.STATEMENT_TIMEOUT_MS / 1000));

        return bounded.query(normalizedSql, rs -> {
            ResultSetMetaData meta = rs.getMetaData();
            int totalCols = meta.getColumnCount();
            int keptCols = Math.min(totalCols, SqlConstraints.MAX_COLS);
            List<ColumnMeta> cols = new ArrayList<>(keptCols);
            for (int i = 1; i <= keptCols; i++) {
                String label = meta.getColumnLabel(i);
                if (label == null || label.isBlank()) {
                    label = "col_" + i;
                }
                String cleanName = sanitizeAndTruncate(label, SqlConstraints.MAX_COL_NAME_CHARS);
                String hint = mapSqlTypeHint(meta.getColumnTypeName(i));
                cols.add(new ColumnMeta(cleanName, hint));
            }

            List<List<Object>> rows = new ArrayList<>();
            boolean hasMore = false;
            while (rs.next()) {
                if (rows.size() >= SqlConstraints.MAX_ROWS) {
                    hasMore = true;
                    break;
                }
                List<Object> row = new ArrayList<>(keptCols);
                for (int i = 1; i <= keptCols; i++) {
                    row.add(encodeCell(rs.getObject(i)));
                }
                rows.add(row);
            }

            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new SqlResultSet(List.copyOf(cols), totalCols, List.copyOf(rows), hasMore, elapsedMs);
        });
    }

    static Object encodeCell(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer) {
            return ((Number) raw).intValue();
        }
        if (raw instanceof Long || raw instanceof BigInteger) {
            return raw.toString();
        }
        if (raw instanceof BigDecimal bd) {
            return sanitizeAndTruncate(bd.toPlainString(), SqlConstraints.MAX_CELL_CHARS);
        }
        if (raw instanceof Float || raw instanceof Double) {
            double d = ((Number) raw).doubleValue();
            if (!Double.isFinite(d)) {
                return sanitizeAndTruncate(String.valueOf(d), SqlConstraints.MAX_CELL_CHARS);
            }
            return sanitizeAndTruncate(BigDecimal.valueOf(d).stripTrailingZeros().toPlainString(), SqlConstraints.MAX_CELL_CHARS);
        }
        if (raw instanceof byte[] bytes) {
            return "\\x...(" + bytes.length + " bytes)";
        }
        if (raw instanceof Timestamp ts) {
            return ts.toInstant().toString();
        }
        if (raw instanceof Instant || raw instanceof OffsetDateTime) {
            return sanitizeAndTruncate(raw.toString(), SqlConstraints.MAX_CELL_CHARS);
        }
        if (raw instanceof java.sql.Date || raw instanceof Time || raw instanceof UUID) {
            return sanitizeAndTruncate(raw.toString(), SqlConstraints.MAX_CELL_CHARS);
        }
        return sanitizeAndTruncate(raw.toString(), SqlConstraints.MAX_CELL_CHARS);
    }

    static String mapSqlTypeHint(String sqlTypeName) {
        if (sqlTypeName == null) {
            return "s";
        }
        String lower = sqlTypeName.toLowerCase(Locale.ROOT);
        if (lower.contains("bool")) {
            return "o";
        }
        if (lower.contains("int") || lower.contains("numeric") || lower.contains("decimal")
                || lower.contains("float") || lower.contains("double") || lower.contains("real")
                || lower.contains("serial")) {
            return "n";
        }
        if (lower.contains("json")) {
            return "j";
        }
        if (lower.contains("timestamp") || lower.contains("date") || lower.contains("time")) {
            return "d";
        }
        if (lower.contains("bytea")) {
            return "b";
        }
        if (lower.contains("uuid")) {
            return "u";
        }
        return "s";
    }

    static String sanitizeAndTruncate(String value, int maxCodePoints) {
        if (value == null) {
            return null;
        }
        StringBuilder clean = new StringBuilder(value.length());
        int cpCount = 0;
        boolean truncated = false;
        int i = 0;
        while (i < value.length()) {
            int cp = value.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == 0) {
                i += charCount;
                continue;
            }
            if (cp < 32 || cp == 127) {
                cp = ' ';
            }
            if (cpCount >= maxCodePoints - 1) {
                if (i + charCount < value.length() || cpCount >= maxCodePoints) {
                    truncated = true;
                    break;
                }
            }
            clean.appendCodePoint(cp);
            cpCount++;
            i += charCount;
        }
        if (truncated) {
            clean.append('…');
        }
        return clean.toString();
    }

    private static RuntimeException mapDataAccessException(DataAccessException ex) {
        Throwable cause = ex.getMostSpecificCause();
        if (cause instanceof SQLException sqlEx) {
            String sqlState = sqlEx.getSQLState();
            if ("57014".equals(sqlState)) {
                return new SqlTimeoutException("SQL query exceeded execution time limit");
            }
            String rawMsg = sqlEx.getMessage() != null ? sqlEx.getMessage() : "Invalid SQL query";
            String firstLine = rawMsg.split("\\R", 2)[0];
            String clean = sanitizeAndTruncate(firstLine, 200);
            return new InvalidSqlQueryException("SQL error" + (sqlState != null ? " (" + sqlState + ")" : "") + ": " + clean);
        }
        return new InvalidSqlQueryException("Failed to execute read-only SQL query");
    }
}
