package com.a2ui.springboot.service;

import com.a2ui.springboot.exception.InvalidInputException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;

/**
 * Manages isolated {@link HikariDataSource} connection pools and flexible SQL execution (DDL, DML,
 * and {@code SELECT}) against the three user business databases ({@code retail}, {@code hr},
 * {@code clinic}).
 *
 * <p>Pools are deliberately kept internal rather than exposed as Spring {@code DataSource} beans so
 * JPA/Hibernate remains strictly bound to the primary {@code a2ui_dev} application database.
 */
@Slf4j
@Service
public class UserDbService {

    private static final int DEFAULT_MAX_ROWS = 50;
    private static final int DEFAULT_TIMEOUT_MS = 3_000;
    private static final Set<String> ALLOWED_DB_KEYS = Set.of("retail", "hr", "clinic");
    private static final Pattern NAMED_PARAM_PATTERN = Pattern.compile("(?<!:):([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern STARTS_WITH_SELECT = Pattern.compile(
            "^\\(*\\s*(SELECT|WITH)\\b",
            Pattern.CASE_INSENSITIVE);

    private final int maxRows;
    private final int queryTimeoutMs;
    private final Map<String, DatabaseDescriptor> descriptors;
    private final Map<String, UserDbPool> pools;
    private final ConcurrentHashMap<UUID, RecordedQuery> sessionQueries = new ConcurrentHashMap<>();

    /**
     * Execution classification for a declarative {@code action.db} statement.
     */
    public enum SqlKind {
        SELECT,
        WRITE
    }

    /**
     * Metadata describing a user business database exposed to AI tools.
     *
     * @param key database identifier ({@code retail}, {@code hr}, or {@code clinic})
     * @param databaseName PostgreSQL database name
     * @param description Vietnamese domain summary
     * @param available {@code true} if credentials are configured and the pool is active
     */
    public record DatabaseSummary(
            String key,
            String databaseName,
            String description,
            boolean available) {
    }

    /**
     * Column metadata for a table inside a user business database.
     *
     * @param columnName column identifier
     * @param dataType PostgreSQL data type
     * @param nullable whether {@code NULL} is permitted
     * @param hasDefault whether a default value/sequence exists
     */
    public record ColumnInfo(
            String columnName,
            String dataType,
            boolean nullable,
            boolean hasDefault) {
    }

    /**
     * Schema summary for a single table.
     *
     * @param tableName table name in {@code public} schema
     * @param columns ordered list of columns
     */
    public record TableSchema(String tableName, List<ColumnInfo> columns) {
    }

    /**
     * Complete schema inspection result for a user database.
     *
     * @param dbKey database identifier
     * @param tables tables and columns in {@code public} schema
     */
    public record SchemaInfo(String dbKey, List<TableSchema> tables) {
    }

    /**
     * Result of a {@code SELECT} execution.
     *
     * @param dbKey database identifier
     * @param rowCount number of rows returned (capped at configured {@code maxRows})
     * @param truncated {@code true} if results hit {@code maxRows}
     * @param rows list of column-value maps in query order
     */
    public record QueryResult(
            String dbKey,
            int rowCount,
            boolean truncated,
            List<Map<String, Object>> rows) {
    }

    /**
     * Result of executing an arbitrary DDL/DML statement via AI {@code executeSql} tool.
     *
     * @param ok {@code true} when execution succeeded
     * @param dbKey target database identifier
     * @param affectedRows affected row count (0 for DDL statements)
     * @param message summary or safe error explanation
     */
    public record ExecuteResult(
            boolean ok,
            String dbKey,
            int affectedRows,
            String message) {
    }

    /**
     * Result of executing a declarative {@code action.db} statement triggered by a UI button.
     *
     * @param success {@code true} when execution succeeded
     * @param kind whether the statement returned rows ({@code SELECT}) or modified schema/rows ({@code WRITE})
     * @param message concise Vietnamese summary or friendly error message
     * @param rows returned rows when {@code kind == SELECT}
     * @param affectedRows affected row count when {@code kind == WRITE}
     */
    public record ActionDbResult(
            boolean success,
            SqlKind kind,
            String message,
            List<Map<String, Object>> rows,
            int affectedRows) {
    }

    /**
     * Captures the latest {@code SELECT} executed during a chat turn so saving the UI template can
     * persist its live query metadata without storing DB row payloads.
     *
     * @param dbKey database identifier
     * @param sql sanitized {@code SELECT} SQL
     */
    public record RecordedQuery(String dbKey, String sql) {
    }

    private record DatabaseDescriptor(
            String key,
            String databaseName,
            String username,
            String password,
            String description) {
    }

    private record UserDbPool(
            HikariDataSource dataSource,
            JdbcTemplate jdbcTemplate,
            NamedParameterJdbcTemplate namedJdbcTemplate,
            TransactionTemplate readOnlyTx,
            TransactionTemplate readWriteTx) {
    }

    /**
     * Initializes isolated connection pools for {@code retail}, {@code hr}, and {@code clinic}
     * whenever their environment passwords are provided.
     *
     * @param host PostgreSQL host (defaults to {@code 127.0.0.1})
     * @param port PostgreSQL port (defaults to {@code 54329})
     * @param maxRows maximum rows returned per {@code SELECT} query
     * @param queryTimeoutMs PostgreSQL {@code statement_timeout} in milliseconds
     * @param retailPassword password for {@code a2ui_user_retail}
     * @param hrPassword password for {@code a2ui_user_hr}
     * @param clinicPassword password for {@code a2ui_user_clinic}
     */
    public UserDbService(
            @Value("${a2ui.user-dbs.host:127.0.0.1}") String host,
            @Value("${a2ui.user-dbs.port:54329}") int port,
            @Value("${a2ui.user-dbs.max-rows:" + DEFAULT_MAX_ROWS + "}") int maxRows,
            @Value("${a2ui.user-dbs.query-timeout-ms:" + DEFAULT_TIMEOUT_MS + "}") int queryTimeoutMs,
            @Value("${a2ui.user-dbs.retail-password:}") String retailPassword,
            @Value("${a2ui.user-dbs.hr-password:}") String hrPassword,
            @Value("${a2ui.user-dbs.clinic-password:}") String clinicPassword) {
        this.maxRows = maxRows > 0 ? maxRows : DEFAULT_MAX_ROWS;
        this.queryTimeoutMs = queryTimeoutMs > 0 ? queryTimeoutMs : DEFAULT_TIMEOUT_MS;

        Map<String, DatabaseDescriptor> descMap = new LinkedHashMap<>();
        descMap.put("retail", new DatabaseDescriptor(
                "retail", "a2ui_user_retail", "a2ui_user_retail", retailPassword,
                "Dữ liệu bán lẻ & đơn hàng (mặc định có bảng retail_orders, có thể tạo/sửa bảng mới)"));
        descMap.put("hr", new DatabaseDescriptor(
                "hr", "a2ui_user_hr", "a2ui_user_hr", hrPassword,
                "Dữ liệu nhân sự & lương thưởng (mặc định có bảng employee_records, có thể tạo/sửa bảng mới)"));
        descMap.put("clinic", new DatabaseDescriptor(
                "clinic", "a2ui_user_clinic", "a2ui_user_clinic", clinicPassword,
                "Dữ liệu phòng khám & lịch khám bệnh (mặc định có bảng clinic_visits, có thể tạo/sửa bảng mới)"));
        this.descriptors = Collections.unmodifiableMap(descMap);

        Map<String, UserDbPool> poolMap = new LinkedHashMap<>();
        for (DatabaseDescriptor desc : descMap.values()) {
            if (!StringUtils.hasText(desc.password())) {
                log.info("User DB '{}' not configured (blank password); skipping pool creation", desc.key());
                continue;
            }
            poolMap.put(desc.key(), buildPool(host, port, desc, this.maxRows));
            log.info("Initialized isolated pool for user DB '{}' (db={})", desc.key(), desc.databaseName());
        }
        this.pools = Collections.unmodifiableMap(poolMap);
    }

    /**
     * Closes all internal {@link HikariDataSource} pools cleanly on application shutdown.
     */
    @PreDestroy
    void shutdown() {
        for (Map.Entry<String, UserDbPool> entry : pools.entrySet()) {
            try {
                entry.getValue().dataSource().close();
            } catch (RuntimeException ex) {
                log.warn("Failed closing user DB pool '{}': {}", entry.getKey(), ex.getMessage());
            }
        }
    }

    /**
     * Validates and normalizes a user database key against the three isolated user pools.
     *
     * @param rawDbKey candidate database key ({@code retail}, {@code hr}, or {@code clinic})
     * @return trimmed lowercase key
     */
    public String requireValidDbKey(String rawDbKey) {
        if (rawDbKey == null || rawDbKey.isBlank()) {
            throw new InvalidInputException("Thiếu mã cơ sở dữ liệu (chỉ hỗ trợ: retail, hr, clinic)");
        }
        String normalized = rawDbKey.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_DB_KEYS.contains(normalized)) {
            throw new InvalidInputException(
                    "Cơ sở dữ liệu không hợp lệ hoặc không được phép truy cập: " + normalized);
        }
        return normalized;
    }

    /**
     * Ensures an SQL statement is non-blank and free of NUL bytes without blocking DDL or DML.
     *
     * @param rawSql candidate SQL text
     * @return trimmed SQL statement
     */
    public String requireCleanSql(String rawSql) {
        if (rawSql == null) {
            throw new InvalidInputException("Câu lệnh SQL không được để trống");
        }
        if (rawSql.indexOf('\u0000') >= 0) {
            throw new InvalidInputException("Câu lệnh SQL chứa ký tự không hợp lệ");
        }
        String trimmed = rawSql.trim();
        if (trimmed.isEmpty()) {
            throw new InvalidInputException("Câu lệnh SQL không được để trống");
        }
        return trimmed;
    }

    /**
     * Lists all known user business databases and whether each is currently configured.
     *
     * @return list of {@link DatabaseSummary}
     */
    public List<DatabaseSummary> listDatabases() {
        List<DatabaseSummary> result = new ArrayList<>(descriptors.size());
        for (DatabaseDescriptor desc : descriptors.values()) {
            result.add(new DatabaseSummary(
                    desc.key(),
                    desc.databaseName(),
                    desc.description(),
                    pools.containsKey(desc.key())));
        }
        return result;
    }

    /**
     * Inspects public tables and columns in the requested user database using fixed catalog SQL.
     *
     * @param rawDbKey database key ({@code retail}, {@code hr}, or {@code clinic})
     * @return {@link SchemaInfo} containing all tables and columns
     */
    public SchemaInfo describeDatabase(String rawDbKey) {
        String dbKey = requireValidDbKey(rawDbKey);
        UserDbPool pool = requirePool(dbKey);

        List<Map<String, Object>> rawCols = pool.readOnlyTx().execute(status -> {
            applyLocalTimeout(pool.jdbcTemplate());
            return pool.jdbcTemplate().queryForList("""
                    SELECT table_name, column_name, data_type, is_nullable, column_default
                    FROM information_schema.columns
                    WHERE table_schema = 'public'
                    ORDER BY table_name, ordinal_position
                    """);
        });

        Map<String, List<ColumnInfo>> byTable = new LinkedHashMap<>();
        if (rawCols != null) {
            for (Map<String, Object> row : rawCols) {
                String tableName = String.valueOf(row.get("table_name"));
                String colName = String.valueOf(row.get("column_name"));
                String dataType = String.valueOf(row.get("data_type"));
                boolean nullable = "YES".equalsIgnoreCase(String.valueOf(row.get("is_nullable")));
                boolean hasDefault = row.get("column_default") != null;
                byTable.computeIfAbsent(tableName, ignored -> new ArrayList<>())
                        .add(new ColumnInfo(colName, dataType, nullable, hasDefault));
            }
        }

        List<TableSchema> tables = new ArrayList<>(byTable.size());
        for (Map.Entry<String, List<ColumnInfo>> entry : byTable.entrySet()) {
            tables.add(new TableSchema(entry.getKey(), entry.getValue()));
        }
        return new SchemaInfo(dbKey, tables);
    }

    /**
     * Executes a {@code SELECT} query on a user database, bounded by {@code statement_timeout} and
     * {@code maxRows}.
     *
     * @param rawDbKey target database key
     * @param rawSql SQL {@code SELECT} statement
     * @return query rows and truncation flag
     */
    public QueryResult executeSelect(String rawDbKey, String rawSql) {
        String dbKey = requireValidDbKey(rawDbKey);
        String sql = requireCleanSql(rawSql);
        UserDbPool pool = requirePool(dbKey);

        List<Map<String, Object>> rows = pool.readOnlyTx().execute(status -> {
            applyLocalTimeout(pool.jdbcTemplate());
            return pool.jdbcTemplate().queryForList(sql);
        });
        List<Map<String, Object>> safeRows = normalizeRows(rows);
        boolean truncated = safeRows.size() >= maxRows;
        log.info("Executed user DB SELECT dbKey={} rows={} truncated={}", dbKey, safeRows.size(), truncated);
        return new QueryResult(dbKey, safeRows.size(), truncated, safeRows);
    }

    /**
     * Executes an arbitrary DDL or DML statement (such as {@code CREATE TABLE}, {@code ALTER TABLE},
     * {@code INSERT}, {@code UPDATE}, or {@code DELETE}) on one of the three user databases.
     *
     * @param rawDbKey target database key ({@code retail}, {@code hr}, or {@code clinic})
     * @param rawSql SQL DDL or DML statement
     * @return {@link ExecuteResult} with affected row count or friendly error message
     */
    public ExecuteResult executeStatement(String rawDbKey, String rawSql) {
        String dbKey = requireValidDbKey(rawDbKey);
        String sql = requireCleanSql(rawSql);
        UserDbPool pool = requirePool(dbKey);

        try {
            Integer affected = pool.readWriteTx().execute(status -> {
                applyLocalTimeout(pool.jdbcTemplate());
                return pool.jdbcTemplate().update(sql);
            });
            int count = affected != null ? affected : 0;
            log.info("Executed user DB statement dbKey={} affectedRows={}", dbKey, count);
            return new ExecuteResult(true, dbKey, count, "Thực thi câu lệnh SQL thành công.");
        } catch (DataAccessException ex) {
            String friendly = mapFriendlySqlError(ex);
            log.warn("User DB statement failed dbKey={} sqlState={} detail={}",
                    dbKey, extractSqlState(ex), friendly);
            return new ExecuteResult(false, dbKey, 0, friendly);
        }
    }

    /**
     * Validates structural completeness of a declarative {@code action.db} specification inside
     * {@code chat_ui} (target DB key, non-blank SQL, and declared parameter bindings).
     *
     * @param dbSpec JSON object under {@code node.action.db}
     * @throws InvalidInputException if required keys or parameter mappings are malformed
     */
    public void validateDeclaredDbSpec(JsonNode dbSpec) {
        if (dbSpec == null || !dbSpec.isObject()) {
            throw new InvalidInputException("Cấu hình action.db phải là JSON object");
        }
        String dbKey = requireValidDbKey(dbSpec.path("k").asString(null));
        String sql = requireCleanSql(dbSpec.path("sql").asString(null));

        JsonNode paramsNode = dbSpec.get("p");
        if (paramsNode != null && !paramsNode.isNull()) {
            if (!paramsNode.isObject()) {
                throw new InvalidInputException("Trường action.db.p phải là object ánh xạ tham số");
            }
            for (Map.Entry<String, JsonNode> entry : paramsNode.properties()) {
                if (entry.getValue() == null || !entry.getValue().isString()
                        || entry.getValue().asString().isBlank()) {
                    throw new InvalidInputException("Đường dẫn state của tham số '" + entry.getKey() + "' không hợp lệ");
                }
            }
        }

        Matcher matcher = NAMED_PARAM_PATTERN.matcher(sql);
        while (matcher.find()) {
            String paramName = matcher.group(1);
            if (paramsNode == null || !paramsNode.has(paramName)) {
                throw new InvalidInputException(
                        "Tham số :" + paramName + " trong action.db.sql chưa được khai báo trong action.db.p (db=" + dbKey + ")");
            }
        }

        JsonNode refreshSqlNode = dbSpec.get("refreshSql");
        if (refreshSqlNode != null && !refreshSqlNode.isNull()) {
            if (!refreshSqlNode.isString() || refreshSqlNode.asString().isBlank()) {
                throw new InvalidInputException("Trường action.db.refreshSql phải là chuỗi SQL hợp lệ");
            }
            requireCleanSql(refreshSqlNode.asString());
        }
    }

    /**
     * Validates every {@code action.db} declaration across all nodes in a canonical UI tree.
     *
     * @param ui canonical flat {@code chat_ui} JSON
     * @throws InvalidInputException if a non-button declares {@code action.db} or config is malformed
     */
    public void validateDeclaredDbActionsInUi(JsonNode ui) {
        JsonNode nodes = ui != null ? ui.get("nodes") : null;
        if (nodes == null || !nodes.isObject()) {
            return;
        }
        for (Map.Entry<String, JsonNode> entry : nodes.properties()) {
            JsonNode node = entry.getValue();
            if (node == null || !node.isObject()) {
                continue;
            }
            JsonNode action = node.get("action");
            if (action != null && action.isObject() && action.has("db")) {
                if (!"button".equals(node.path("type").asString(""))) {
                    throw new InvalidInputException("Chỉ component button mới được khai báo action.db");
                }
                validateDeclaredDbSpec(action.get("db"));
            }
        }
    }

    /**
     * Executes a server-persisted declarative {@code action.db} operation directly via
     * {@link NamedParameterJdbcTemplate} without calling Gemini (supporting {@code SELECT}, DML,
     * and DDL such as {@code CREATE TABLE} / {@code ALTER TABLE}).
     *
     * @param dbSpec server-stored {@code node.action.db} JSON object from {@code chat_ui}
     * @param latestState latest UI state submitted with {@code UiActionRequest}
     * @param actionPayload optional action payload (e.g. {@code rowItem} from a {@code list} row)
     * @return {@link ActionDbResult} describing success/failure and returned/affected rows
     */
    public ActionDbResult executeDeclaredAction(
            JsonNode dbSpec, JsonNode latestState, JsonNode actionPayload) {
        validateDeclaredDbSpec(dbSpec);
        String dbKey = requireValidDbKey(dbSpec.path("k").asString(null));
        String sql = requireCleanSql(dbSpec.path("sql").asString(null));
        SqlKind kind = STARTS_WITH_SELECT.matcher(sql).find() ? SqlKind.SELECT : SqlKind.WRITE;
        UserDbPool pool = requirePool(dbKey);

        MapSqlParameterSource paramSource = bindParameters(dbSpec.get("p"), latestState, actionPayload);
        String okMsg = dbSpec.path("okMsg").asString("");

        try {
            if (kind == SqlKind.SELECT) {
                List<Map<String, Object>> rows = pool.readOnlyTx().execute(status -> {
                    applyLocalTimeout(pool.jdbcTemplate());
                    return pool.namedJdbcTemplate().queryForList(sql, paramSource);
                });
                List<Map<String, Object>> safeRows = normalizeRows(rows);
                String msg = !okMsg.isBlank()
                        ? okMsg.trim()
                        : "Đã tải " + safeRows.size() + " kết quả mới nhất từ dữ liệu " + dbKey + ".";
                log.info("Executed declarative SELECT action dbKey={} rows={}", dbKey, safeRows.size());
                return new ActionDbResult(true, SqlKind.SELECT, msg, safeRows, 0);
            }

            Integer affected = pool.readWriteTx().execute(status -> {
                applyLocalTimeout(pool.jdbcTemplate());
                return pool.namedJdbcTemplate().update(sql, paramSource);
            });
            int count = affected != null ? affected : 0;
            String msg = !okMsg.isBlank()
                    ? okMsg.trim()
                    : "Đã thực thi thao tác trên cơ sở dữ liệu " + dbKey + " (" + count + " dòng ảnh hưởng).";
            log.info("Executed declarative WRITE action dbKey={} affectedRows={}", dbKey, count);
            return new ActionDbResult(true, SqlKind.WRITE, msg, List.of(), count);
        } catch (DataAccessException ex) {
            String friendly = mapFriendlySqlError(ex);
            log.warn("Declarative DB action failed dbKey={} sqlState={} detail={}",
                    dbKey, extractSqlState(ex), friendly);
            return new ActionDbResult(false, kind, friendly, List.of(), 0);
        }
    }

    /**
     * Records the latest successful {@code SELECT} executed by Gemini during an active session turn.
     *
     * @param sessionId active chat session identifier
     * @param dbKey user database key
     * @param sql {@code SELECT} statement
     */
    public void recordSessionQuery(UUID sessionId, String dbKey, String sql) {
        if (sessionId != null && dbKey != null && sql != null) {
            sessionQueries.put(sessionId, new RecordedQuery(dbKey, sql));
        }
    }

    /**
     * Reads and removes any recorded query for the completed or aborted turn.
     *
     * @param sessionId active chat session identifier
     * @return recorded query if a tool {@code SELECT} ran during this turn
     */
    public Optional<RecordedQuery> consumeSessionQuery(UUID sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(sessionQueries.remove(sessionId));
    }

    /**
     * Clears any recorded query state for {@code sessionId} (typically called in {@code finally}).
     *
     * @param sessionId active chat session identifier
     */
    public void clearSessionQuery(UUID sessionId) {
        if (sessionId != null) {
            sessionQueries.remove(sessionId);
        }
    }

    private UserDbPool requirePool(String dbKey) {
        UserDbPool pool = pools.get(dbKey);
        if (pool == null) {
            throw new InvalidInputException(
                    "Cơ sở dữ liệu '" + dbKey + "' chưa được cấu hình mật khẩu kết nối");
        }
        return pool;
    }

    private void applyLocalTimeout(JdbcTemplate jdbc) {
        jdbc.execute("SET LOCAL statement_timeout = '" + queryTimeoutMs + "ms'");
    }

    private static UserDbPool buildPool(
            String host, int port, DatabaseDescriptor desc, int maxRows) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("a2ui-userdb-" + desc.key());
        config.setJdbcUrl("jdbc:postgresql://" + host + ":" + port + "/" + desc.databaseName());
        config.setUsername(desc.username());
        config.setPassword(desc.password());
        config.setDriverClassName("org.postgresql.Driver");
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3_000);
        config.setValidationTimeout(2_000);

        HikariDataSource ds = new HikariDataSource(config);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.setMaxRows(maxRows);
        NamedParameterJdbcTemplate namedJdbc = new NamedParameterJdbcTemplate(jdbc);

        DataSourceTransactionManager txMgr = new DataSourceTransactionManager(ds);
        TransactionTemplate readOnlyTx = new TransactionTemplate(txMgr);
        readOnlyTx.setReadOnly(true);
        readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        TransactionTemplate readWriteTx = new TransactionTemplate(txMgr);
        readWriteTx.setReadOnly(false);
        readWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        return new UserDbPool(ds, jdbc, namedJdbc, readOnlyTx, readWriteTx);
    }

    private static MapSqlParameterSource bindParameters(
            JsonNode paramMap, JsonNode latestState, JsonNode actionPayload) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        if (paramMap == null || !paramMap.isObject()) {
            return params;
        }
        JsonNode rowItem = actionPayload != null && actionPayload.isObject()
                ? actionPayload.get("rowItem")
                : null;

        for (Map.Entry<String, JsonNode> entry : paramMap.properties()) {
            String paramName = entry.getKey();
            String statePath = entry.getValue().asString("");
            JsonNode rawVal;
            if (statePath.startsWith("item.") && rowItem != null && rowItem.isObject()) {
                rawVal = readDotPath(rowItem, statePath.substring("item.".length()));
            } else {
                rawVal = readDotPath(latestState, statePath);
            }
            params.addValue(paramName, toSqlValue(rawVal));
        }
        return params;
    }

    private static JsonNode readDotPath(JsonNode root, String path) {
        if (root == null || root.isNull() || path == null || path.isBlank()) {
            return null;
        }
        JsonNode current = root;
        for (String segment : path.split("\\.")) {
            if (current == null || current.isNull()) {
                return null;
            }
            if (current.isObject()) {
                current = current.get(segment);
            } else if (current.isArray()) {
                try {
                    int idx = Integer.parseInt(segment);
                    current = idx >= 0 && idx < current.size() ? current.get(idx) : null;
                } catch (NumberFormatException ex) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return current;
    }

    private static Object toSqlValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.decimalValue();
        }
        if (node.isString()) {
            String trimmed = node.asString().trim();
            // Convert blank strings to null so NOT NULL checks and CAST(:x AS INTEGER/DATE) behave cleanly.
            return trimmed.isEmpty() ? null : trimmed;
        }
        return node.asString();
    }

    private static List<Map<String, Object>> normalizeRows(List<Map<String, Object>> rawRows) {
        if (rawRows == null || rawRows.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> normalized = new ArrayList<>(rawRows.size());
        for (Map<String, Object> row : rawRows) {
            Map<String, Object> copy = new LinkedHashMap<>(row.size());
            for (Map.Entry<String, Object> entry : row.entrySet()) {
                copy.put(entry.getKey(), normalizeJdbcValue(entry.getValue()));
            }
            normalized.add(copy);
        }
        return normalized;
    }

    private static Object normalizeJdbcValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Date sqlDate) {
            return sqlDate.toLocalDate().toString();
        }
        if (value instanceof java.sql.Timestamp ts) {
            return ts.toInstant().toString();
        }
        if (value instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant().toString();
        }
        return value;
    }

    private static String extractSqlState(Throwable ex) {
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
        }
        return null;
    }

    private static String mapFriendlySqlError(DataAccessException ex) {
        String sqlState = extractSqlState(ex);
        if ("23505".equals(sqlState)) {
            return "Không thể lưu dữ liệu vì mã hoặc giá trị duy nhất đã tồn tại trong cơ sở dữ liệu.";
        }
        if ("23502".equals(sqlState)) {
            return "Vui lòng điền đầy đủ các trường bắt buộc trước khi lưu.";
        }
        if ("23514".equals(sqlState) || "23503".equals(sqlState)) {
            return "Dữ liệu nhập vào chưa khớp ràng buộc hợp lệ của cơ sở dữ liệu.";
        }
        if ("22P02".equals(sqlState) || "22007".equals(sqlState) || "22008".equals(sqlState)) {
            return "Sai định dạng số, logic đúng/sai hoặc ngày tháng. Vui lòng kiểm tra lại giá trị đã nhập.";
        }
        if ("22001".equals(sqlState)) {
            return "Một trường văn bản vượt quá độ dài tối đa cho phép trong cơ sở dữ liệu.";
        }
        if ("42P07".equals(sqlState)) {
            return "Bảng cần tạo đã tồn tại trong cơ sở dữ liệu.";
        }
        if ("42701".equals(sqlState)) {
            return "Cột cần thêm đã tồn tại trong bảng.";
        }
        if ("42P01".equals(sqlState)) {
            return "Bảng được tham chiếu không tồn tại trong cơ sở dữ liệu.";
        }
        if ("42703".equals(sqlState)) {
            return "Tên cột không tồn tại trong bảng.";
        }
        if ("42601".equals(sqlState)) {
            return "Câu lệnh SQL chưa đúng cú pháp PostgreSQL.";
        }
        if ("42501".equals(sqlState)) {
            return "Role kết nối không đủ quyền thực hiện thao tác này trên PostgreSQL.";
        }
        if ("57014".equals(sqlState)) {
            return "Thao tác cơ sở dữ liệu vượt quá thời gian cho phép, vui lòng thử lại.";
        }
        return "Không thể thực thi thao tác trên cơ sở dữ liệu. Vui lòng kiểm tra lại dữ liệu hoặc câu lệnh SQL.";
    }
}
