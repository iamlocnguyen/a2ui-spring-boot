package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.dto.SchemaSnapshot.ColumnInfo;
import com.a2ui.springboot.dto.SchemaSnapshot.TableInfo;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Dynamically introspects live PostgreSQL tables, columns, and foreign keys with TTL caching and zero hardcoded names.
 */
@Service
public class SchemaIntrospectionService {

    private static final Logger log = LoggerFactory.getLogger(SchemaIntrospectionService.class);
    private static final Pattern SAFE_IDENT_RE = Pattern.compile("^[A-Za-z0-9_]{1,64}$");
    private static final int MAX_COLS_PER_TABLE = 20;

    private static final String COLUMNS_SQL = """
            SELECT c.table_name, c.column_name, c.data_type, c.is_nullable, c.column_default
            FROM information_schema.columns c
            JOIN information_schema.tables t USING (table_schema, table_name)
            WHERE c.table_schema = ? AND t.table_type = 'BASE TABLE'
            ORDER BY c.table_name, c.ordinal_position
            """;

    private static final String FKS_SQL = """
            SELECT src.relname AS src_table, sa.attname AS src_col,
                   dst.relname AS dst_table, da.attname AS dst_col
            FROM pg_constraint k
            JOIN pg_class src ON src.oid = k.conrelid
            JOIN pg_class dst ON dst.oid = k.confrelid
            JOIN pg_namespace n ON n.oid = src.relnamespace
            CROSS JOIN LATERAL unnest(k.conkey, k.confkey) AS u(sc, dc)
            JOIN pg_attribute sa ON sa.attrelid = src.oid AND sa.attnum = u.sc
            JOIN pg_attribute da ON da.attrelid = dst.oid AND da.attnum = u.dc
            WHERE k.contype = 'f' AND n.nspname = ?
            """;

    private record CacheEntry(SchemaSnapshot snapshot) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate readOnlyTx;
    private final Clock clock;
    private final String schemaName;
    private final Duration cacheTtl;
    private final int maxPromptChars;
    private final List<String> excludedTablePrefixes;
    private final List<String> sensitiveColumnTokens;
    private final UserDatabaseRegistry userDatabaseRegistry;

    private final ConcurrentHashMap<String, CacheEntry> cacheByDb = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locksByDb = new ConcurrentHashMap<>();

    public SchemaIntrospectionService(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            Clock clock,
            String schemaName,
            long cacheTtlSeconds,
            int maxPromptChars,
            String excludedTablePrefixes,
            String sensitiveColumnTokens
    ) {
        this(jdbcTemplate, transactionManager, clock, schemaName, cacheTtlSeconds,
                maxPromptChars, excludedTablePrefixes, sensitiveColumnTokens, null);
    }

    @Autowired
    public SchemaIntrospectionService(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            Clock clock,
            @Value("${a2ui.sql.schema-name:public}") String schemaName,
            @Value("${a2ui.sql.schema-cache-ttl-seconds:60}") long cacheTtlSeconds,
            @Value("${a2ui.sql.schema-prompt-max-chars:2500}") int maxPromptChars,
            @Value("${a2ui.sql.excluded-table-prefixes:flyway_}") String excludedTablePrefixes,
            @Value("${a2ui.sql.sensitive-column-tokens:password,secret,api_key,token}") String sensitiveColumnTokens,
            @Autowired(required = false) UserDatabaseRegistry userDatabaseRegistry
    ) {
        this.jdbcTemplate = jdbcTemplate;
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setReadOnly(true);
        tx.setTimeout(3);
        this.readOnlyTx = tx;
        this.clock = clock;
        this.schemaName = (schemaName == null || schemaName.isBlank()) ? "public" : schemaName.strip();
        this.cacheTtl = Duration.ofSeconds(Math.max(0L, cacheTtlSeconds));
        this.maxPromptChars = Math.max(400, maxPromptChars);
        this.excludedTablePrefixes = parseCsvLower(excludedTablePrefixes);
        this.sensitiveColumnTokens = parseCsvLower(sensitiveColumnTokens);
        this.userDatabaseRegistry = userDatabaseRegistry;
    }

    public SchemaSnapshot getSnapshot() {
        return getSnapshot(UserDatabaseRegistry.DEFAULT_KEY);
    }

    public SchemaSnapshot getSnapshot(String dbKey) {
        String effectiveKey = (dbKey == null || dbKey.isBlank())
                ? UserDatabaseRegistry.DEFAULT_KEY
                : dbKey.strip();
        JdbcTemplate targetJdbc = this.jdbcTemplate;
        TransactionTemplate targetTx = this.readOnlyTx;
        if (userDatabaseRegistry != null) {
            UserDatabaseRegistry.UserDatabase db = userDatabaseRegistry.resolveOrDefault(effectiveKey);
            effectiveKey = db.key();
            targetJdbc = db.jdbcTemplate();
            targetTx = db.readOnlyTx();
        }

        CacheEntry entry = cacheByDb.get(effectiveKey);
        Instant now = clock.instant();
        if (entry != null && isFresh(entry.snapshot(), now)) {
            return entry.snapshot();
        }
        Object lock = locksByDb.computeIfAbsent(effectiveKey, k -> new Object());
        synchronized (lock) {
            entry = cacheByDb.get(effectiveKey);
            now = clock.instant();
            if (entry != null && isFresh(entry.snapshot(), now)) {
                return entry.snapshot();
            }
            try {
                SchemaSnapshot fresh = fetchLiveSnapshot(targetJdbc, targetTx, now);
                cacheByDb.put(effectiveKey, new CacheEntry(fresh));
                return fresh;
            } catch (Exception ex) {
                log.warn("Schema introspection failed for db '{}' ({}), falling back to stale/empty snapshot",
                        effectiveKey, ex.getClass().getSimpleName());
                return entry != null ? entry.snapshot() : new SchemaSnapshot(List.of(), now);
            }
        }
    }

    public void invalidate() {
        invalidate(UserDatabaseRegistry.DEFAULT_KEY);
    }

    public void invalidate(String dbKey) {
        if (dbKey == null || dbKey.isBlank()) {
            cacheByDb.clear();
            return;
        }
        cacheByDb.remove(dbKey.strip());
    }

    public String formatForPrompt(SchemaSnapshot snapshot, String userPrompt) {
        return formatForPrompt(snapshot, userPrompt, maxPromptChars);
    }

    public String formatForPrompt(SchemaSnapshot snapshot, String userPrompt, int budgetChars) {
        if (snapshot == null || snapshot.isEmpty()) {
            return "";
        }
        Set<String> queryTokens = extractTokens(userPrompt);
        List<TableInfo> ranked = snapshot.tables().stream()
                .sorted(Comparator
                        .<TableInfo>comparingInt(t -> scoreTable(t, queryTokens))
                        .reversed()
                        .thenComparing(TableInfo::name))
                .toList();

        List<String> renderedLines = ranked.stream().map(SchemaIntrospectionService::renderTableLine).toList();
        int totalFullChars = renderedLines.stream().mapToInt(String::length).sum()
                + Math.max(0, renderedLines.size() - 1);
        int tableBudget = totalFullChars <= budgetChars
                ? budgetChars
                : Math.max(0, budgetChars - Math.min(140, budgetChars / 3));

        StringBuilder out = new StringBuilder();
        List<String> overflowNames = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            String line = renderedLines.get(i);
            int nextLen = out.isEmpty() ? line.length() : out.length() + 1 + line.length();
            if (nextLen <= tableBudget) {
                if (!out.isEmpty()) {
                    out.append('\n');
                }
                out.append(line);
            } else {
                overflowNames.add(ranked.get(i).name());
            }
        }

        if (!overflowNames.isEmpty() && out.length() < budgetChars - 20) {
            StringBuilder other = new StringBuilder("\nother tables: ");
            int shown = 0;
            for (String name : overflowNames) {
                String sep = shown == 0 ? "" : ", ";
                if (out.length() + other.length() + sep.length() + name.length() + 15 > budgetChars) {
                    int remaining = overflowNames.size() - shown;
                    other.append(" (+").append(remaining).append(" more)");
                    break;
                }
                other.append(sep).append(name);
                shown++;
            }
            if (shown > 0) {
                out.append(other);
            }
        }
        return out.toString();
    }

    private SchemaSnapshot fetchLiveSnapshot(JdbcTemplate targetJdbc, TransactionTemplate targetTx, Instant capturedAt) {
        return targetTx.execute(status -> {
            DataSource ds = targetJdbc.getDataSource();
            JdbcTemplate bounded = ds != null ? new JdbcTemplate(ds) : targetJdbc;
            bounded.setQueryTimeout(3);

            Map<String, String> fkMap = new HashMap<>();
            Map<String, Integer> fkDegree = new HashMap<>();
            bounded.query(FKS_SQL, rs -> {
                String srcTable = rs.getString("src_table");
                String srcCol = rs.getString("src_col");
                String dstTable = rs.getString("dst_table");
                String dstCol = rs.getString("dst_col");
                if (isSafeIdent(srcTable) && isSafeIdent(srcCol) && isSafeIdent(dstTable) && isSafeIdent(dstCol)) {
                    fkMap.put(srcTable + "." + srcCol, dstTable + "." + dstCol);
                    fkDegree.merge(srcTable, 1, Integer::sum);
                    fkDegree.merge(dstTable, 1, Integer::sum);
                }
            }, schemaName);

            Map<String, List<ColumnInfo>> byTable = new LinkedHashMap<>();
            bounded.query(COLUMNS_SQL, rs -> {
                String table = rs.getString("table_name");
                String col = rs.getString("column_name");
                String dataType = rs.getString("data_type");
                String nullableStr = rs.getString("is_nullable");
                String colDefault = rs.getString("column_default");
                if (!isSafeIdent(table) || !isSafeIdent(col)) {
                    return;
                }
                if (isExcludedTable(table) || isSensitiveColumn(col)) {
                    return;
                }
                String fkTarget = fkMap.get(table + "." + col);
                boolean nullable = "YES".equalsIgnoreCase(nullableStr);
                boolean hasDefault = colDefault != null && !colDefault.isBlank();
                byTable.computeIfAbsent(table, k -> new ArrayList<>())
                        .add(new ColumnInfo(col, abbreviateType(dataType), nullable, fkTarget, hasDefault));
            }, schemaName);

            List<TableInfo> tables = new ArrayList<>(byTable.size());
            for (Map.Entry<String, List<ColumnInfo>> entry : byTable.entrySet()) {
                tables.add(new TableInfo(
                        entry.getKey(),
                        entry.getValue(),
                        fkDegree.getOrDefault(entry.getKey(), 0)
                ));
            }
            return new SchemaSnapshot(tables, capturedAt);
        });
    }

    private boolean isFresh(SchemaSnapshot cached, Instant now) {
        if (cacheTtl.isZero()) {
            return false;
        }
        return Duration.between(cached.capturedAt(), now).compareTo(cacheTtl) < 0;
    }

    private boolean isExcludedTable(String tableName) {
        String lower = tableName.toLowerCase(Locale.ROOT);
        for (String prefix : excludedTablePrefixes) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private boolean isSensitiveColumn(String colName) {
        String lower = colName.toLowerCase(Locale.ROOT);
        for (String token : sensitiveColumnTokens) {
            if (lower.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSafeIdent(String ident) {
        return ident != null && SAFE_IDENT_RE.matcher(ident).matches();
    }

    private static String renderTableLine(TableInfo table) {
        StringBuilder sb = new StringBuilder();
        sb.append(table.name()).append('(');
        List<ColumnInfo> cols = table.columns();
        int limit = Math.min(cols.size(), MAX_COLS_PER_TABLE);
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            ColumnInfo col = cols.get(i);
            sb.append(col.name()).append(':').append(col.compactType());
            if (col.fkTarget() != null) {
                sb.append("->").append(col.fkTarget());
            }
        }
        if (cols.size() > limit) {
            sb.append(", +").append(cols.size() - limit).append(" cols");
        }
        sb.append(')');
        return sb.toString();
    }

    private static int scoreTable(TableInfo table, Set<String> queryTokens) {
        int score = table.fkDegree();
        if (queryTokens.isEmpty()) {
            return score;
        }
        String tableLower = table.name().toLowerCase(Locale.ROOT);
        for (String token : queryTokens) {
            if (tableLower.contains(token)) {
                score += 10;
            }
            for (ColumnInfo col : table.columns()) {
                if (col.name().toLowerCase(Locale.ROOT).contains(token)) {
                    score += 3;
                }
            }
        }
        return score;
    }

    private static Set<String> extractTokens(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> tokens = new HashSet<>();
        for (String part : raw.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+")) {
            if (part.length() >= 2) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    private static String abbreviateType(String rawType) {
        if (rawType == null) {
            return "text";
        }
        String lower = rawType.toLowerCase(Locale.ROOT);
        if (lower.contains("timestamp")) {
            return "ts";
        }
        if (lower.contains("character") || "text".equals(lower)) {
            return "text";
        }
        if (lower.contains("bigint") || "int8".equals(lower)) {
            return "int8";
        }
        if (lower.contains("integer") || "int4".equals(lower)) {
            return "int";
        }
        if (lower.contains("boolean")) {
            return "bool";
        }
        if (lower.contains("numeric") || lower.contains("decimal")) {
            return "num";
        }
        if (lower.contains("json")) {
            return "json";
        }
        if (lower.contains("uuid")) {
            return "uuid";
        }
        return lower;
    }

    private static List<String> parseCsvLower(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(s -> s.strip().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
