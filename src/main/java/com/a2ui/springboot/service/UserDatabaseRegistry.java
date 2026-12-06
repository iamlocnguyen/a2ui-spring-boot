package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.DatabaseInfoResponse;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Registry of allowlisted user databases with isolated bounded read-only Hikari pools.
 */
public class UserDatabaseRegistry implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(UserDatabaseRegistry.class);
    private static final Pattern DB_KEY_RE = Pattern.compile("^[a-z][a-z0-9_]{1,31}$");
    private static final Pattern SAFE_PG_URL_RE = Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:\\d{1,5}/[a-z][a-z0-9_]{1,62}$");

    public static final String DEFAULT_KEY = "dev";

    public record EntrySpec(
            String key,
            String label,
            String description,
            String tableName,
            String url,
            String username,
            String password
    ) {
        @Override
        public String toString() {
            return "EntrySpec[key=" + key + ", label=" + label + ", tableName=" + tableName + ", password=***]";
        }
    }

    public record UserDatabase(
            String key,
            String label,
            String description,
            String tableName,
            boolean available,
            JdbcTemplate jdbcTemplate,
            TransactionTemplate readOnlyTx,
            JdbcTemplate writeJdbcTemplate,
            TransactionTemplate readWriteTx
    ) {
        public UserDatabase(
                String key,
                String label,
                String description,
                String tableName,
                boolean available,
                JdbcTemplate jdbcTemplate,
                TransactionTemplate readOnlyTx
        ) {
            this(key, label, description, tableName, available, jdbcTemplate, readOnlyTx, jdbcTemplate, null);
        }

        public DatabaseInfoResponse toInfo() {
            return new DatabaseInfoResponse(key, label, description, tableName, available);
        }
    }

    private final String defaultKey;
    private final Map<String, UserDatabase> byKey;
    private final List<HikariDataSource> ownedPools;

    public UserDatabaseRegistry(
            String defaultKey,
            List<EntrySpec> entries,
            JdbcTemplate primaryJdbcTemplate,
            PlatformTransactionManager primaryTxManager
    ) {
        this.defaultKey = isValidKey(defaultKey) ? defaultKey : DEFAULT_KEY;
        Objects.requireNonNull(primaryJdbcTemplate, "primaryJdbcTemplate must not be null");
        Objects.requireNonNull(primaryTxManager, "primaryTxManager must not be null");

        Map<String, UserDatabase> map = new LinkedHashMap<>();
        List<HikariDataSource> pools = new ArrayList<>();

        TransactionTemplate primaryReadOnlyTx = new TransactionTemplate(primaryTxManager);
        primaryReadOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        primaryReadOnlyTx.setReadOnly(true);
        primaryReadOnlyTx.setTimeout(5);

        TransactionTemplate primaryReadWriteTx = new TransactionTemplate(primaryTxManager);
        primaryReadWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        primaryReadWriteTx.setReadOnly(false);
        primaryReadWriteTx.setTimeout(5);

        map.put(DEFAULT_KEY, new UserDatabase(
                DEFAULT_KEY,
                "Default (System Dev)",
                "Primary a2ui_dev database",
                "",
                true,
                primaryJdbcTemplate,
                primaryReadOnlyTx,
                primaryJdbcTemplate,
                primaryReadWriteTx
        ));

        if (entries != null) {
            for (EntrySpec spec : entries) {
                if (spec == null || !isValidKey(spec.key()) || DEFAULT_KEY.equals(spec.key())) {
                    continue;
                }
                String label = (spec.label() == null || spec.label().isBlank()) ? spec.key() : spec.label().strip();
                String desc = spec.description() == null ? "" : spec.description().strip();
                String tableName = spec.tableName() == null ? "" : spec.tableName().strip();

                if (spec.password() == null || spec.password().isBlank()
                        || spec.url() == null || !SAFE_PG_URL_RE.matcher(spec.url().strip()).matches()
                        || spec.username() == null || spec.username().isBlank()) {
                    map.put(spec.key(), new UserDatabase(spec.key(), label, desc, tableName, false, null, null, null, null));
                    continue;
                }

                HikariDataSource roDs = buildBoundedPool(spec, true);
                HikariDataSource rwDs = buildBoundedPool(spec, false);
                pools.add(roDs);
                pools.add(rwDs);

                JdbcTemplate roJdbc = new JdbcTemplate(roDs);
                DataSourceTransactionManager roTxMgr = new DataSourceTransactionManager(roDs);
                TransactionTemplate readOnlyTx = new TransactionTemplate(roTxMgr);
                readOnlyTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                readOnlyTx.setReadOnly(true);
                readOnlyTx.setTimeout(5);

                JdbcTemplate rwJdbc = new JdbcTemplate(rwDs);
                DataSourceTransactionManager rwTxMgr = new DataSourceTransactionManager(rwDs);
                TransactionTemplate readWriteTx = new TransactionTemplate(rwTxMgr);
                readWriteTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                readWriteTx.setReadOnly(false);
                readWriteTx.setTimeout(5);

                map.put(spec.key(), new UserDatabase(
                        spec.key(), label, desc, tableName, true, roJdbc, readOnlyTx, rwJdbc, readWriteTx));
            }
        }

        if (!map.containsKey(this.defaultKey)) {
            throw new IllegalStateException("Configured defaultKey '" + this.defaultKey + "' is not registered");
        }
        this.byKey = Collections.unmodifiableMap(map);
        this.ownedPools = List.copyOf(pools);
    }

    private static HikariDataSource buildBoundedPool(EntrySpec spec, boolean readOnly) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName((readOnly ? "a2ui-user-" : "a2ui-user-rw-") + spec.key());
        hc.setJdbcUrl(spec.url().strip());
        hc.setUsername(spec.username().strip());
        hc.setPassword(spec.password());
        hc.setDriverClassName("org.postgresql.Driver");
        hc.setMaximumPoolSize(readOnly ? 3 : 2);
        hc.setMinimumIdle(0);
        hc.setConnectionTimeout(2_000);
        hc.setValidationTimeout(1_500);
        hc.setIdleTimeout(60_000);
        hc.setMaxLifetime(600_000);
        hc.setReadOnly(readOnly);
        hc.setInitializationFailTimeout(-1);
        hc.addDataSourceProperty("ApplicationName", (readOnly ? "a2ui-" : "a2ui-rw-") + spec.key());
        String options = readOnly
                ? "-c default_transaction_read_only=on -c statement_timeout=3000 -c lock_timeout=1000 -c idle_in_transaction_session_timeout=5000"
                : "-c statement_timeout=3000 -c lock_timeout=1000 -c idle_in_transaction_session_timeout=5000";
        hc.addDataSourceProperty("options", options);
        return new HikariDataSource(hc);
    }

    public static boolean isValidKey(String key) {
        return key != null && DB_KEY_RE.matcher(key).matches();
    }

    public String defaultKey() {
        return defaultKey;
    }

    public UserDatabase resolveOrDefault(String dbKey) {
        String effective = (dbKey == null || dbKey.isBlank()) ? defaultKey : dbKey.strip();
        return require(effective);
    }

    public UserDatabase require(String dbKey) {
        if (!isValidKey(dbKey)) {
            throw new UnknownDatabaseException(dbKey);
        }
        UserDatabase db = byKey.get(dbKey);
        if (db == null) {
            throw new UnknownDatabaseException(dbKey);
        }
        if (!db.available() || db.jdbcTemplate() == null || db.readOnlyTx() == null) {
            throw new DatabaseUnavailableException(dbKey);
        }
        return db;
    }

    public String validateKeyOrDefault(String dbKey) {
        return resolveOrDefault(dbKey).key();
    }

    public List<DatabaseInfoResponse> listDatabases() {
        return byKey.values().stream()
                .map(UserDatabase::toInfo)
                .toList();
    }

    public List<String> allKeys() {
        return List.copyOf(byKey.keySet());
    }

    @Override
    public void destroy() {
        for (HikariDataSource ds : ownedPools) {
            try {
                ds.close();
            } catch (Exception ex) {
                log.warn("Failed closing user database pool '{}': {}", ds.getPoolName(), ex.getMessage());
            }
        }
    }
}
