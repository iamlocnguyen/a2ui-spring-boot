package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.TemplateSqlQueryRecord;
import com.a2ui.springboot.entity.TemplateSqlWriteActionRecord;
import com.a2ui.springboot.entity.UiTemplateRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JDBC-backed persistence for saved A2UI templates and their server-owned SQL read/write definitions.
 */
@Repository
public class UiTemplateRepository {

    private final JdbcTemplate jdbcTemplate;

    public UiTemplateRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public UiTemplateRecord insert(
            UiTemplateRecord record,
            List<TemplateSqlQueryRecord> queries,
            List<TemplateSqlWriteActionRecord> writes
    ) {
        if (record.pinned()) {
            unpinAllForDb(record.dbKey(), record.updatedAt());
        }
        jdbcTemplate.update(
                """
                INSERT INTO ui_template (
                    id, db_key, name, name_normalized, document, initial_state,
                    pinned, source_session_id, source_message_id, source_revision,
                    client_request_id, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.dbKey(),
                record.name(),
                record.nameNormalized(),
                record.canonicalDocumentJson(),
                record.initialStateJson(),
                record.pinned(),
                record.sourceSessionId(),
                record.sourceMessageId(),
                record.sourceRevision(),
                record.clientRequestId(),
                Timestamp.from(record.createdAt()),
                Timestamp.from(record.updatedAt())
        );

        for (TemplateSqlQueryRecord q : queries) {
            jdbcTemplate.update(
                    """
                    INSERT INTO template_sql_query (template_id, query_key, db_key, sql_text, title)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    q.templateId(),
                    q.queryKey(),
                    q.dbKey(),
                    q.sqlText(),
                    q.title()
            );
        }

        for (TemplateSqlWriteActionRecord w : writes) {
            jdbcTemplate.update(
                    """
                    INSERT INTO template_sql_write_action (template_id, action_key, db_key, sql_text, param_names)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    w.templateId(),
                    w.actionKey(),
                    w.dbKey(),
                    w.sqlText(),
                    String.join(",", w.paramNames())
            );
        }
        return record;
    }

    public Optional<UiTemplateRecord> findById(UUID id) {
        List<UiTemplateRecord> rows = jdbcTemplate.query(
                """
                SELECT id, db_key, name, name_normalized, document::text AS document,
                       initial_state::text AS initial_state, pinned,
                       source_session_id, source_message_id, source_revision,
                       client_request_id, created_at, updated_at
                FROM ui_template
                WHERE id = ?
                """,
                this::mapTemplate,
                id
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Optional<UiTemplateRecord> findByClientRequestId(String clientRequestId) {
        if (clientRequestId == null || clientRequestId.isBlank()) {
            return Optional.empty();
        }
        List<UiTemplateRecord> rows = jdbcTemplate.query(
                """
                SELECT id, db_key, name, name_normalized, document::text AS document,
                       initial_state::text AS initial_state, pinned,
                       source_session_id, source_message_id, source_revision,
                       client_request_id, created_at, updated_at
                FROM ui_template
                WHERE client_request_id = ?
                """,
                this::mapTemplate,
                clientRequestId
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<UiTemplateRecord> findByDbKey(String dbKey) {
        return jdbcTemplate.query(
                """
                SELECT id, db_key, name, name_normalized, document::text AS document,
                       initial_state::text AS initial_state, pinned,
                       source_session_id, source_message_id, source_revision,
                       client_request_id, created_at, updated_at
                FROM ui_template
                WHERE db_key = ?
                ORDER BY pinned DESC, updated_at DESC, id DESC
                """,
                this::mapTemplate,
                dbKey
        );
    }

    public Optional<UiTemplateRecord> findPinnedByDbKey(String dbKey) {
        List<UiTemplateRecord> rows = jdbcTemplate.query(
                """
                SELECT id, db_key, name, name_normalized, document::text AS document,
                       initial_state::text AS initial_state, pinned,
                       source_session_id, source_message_id, source_revision,
                       client_request_id, created_at, updated_at
                FROM ui_template
                WHERE db_key = ? AND pinned = TRUE
                LIMIT 1
                """,
                this::mapTemplate,
                dbKey
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public boolean existsByDbKeyAndNameNormalized(String dbKey, String nameNormalized) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ui_template WHERE db_key = ? AND name_normalized = ?",
                Integer.class,
                dbKey,
                nameNormalized
        );
        return count != null && count > 0;
    }

    public int countByDbKey(String dbKey) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ui_template WHERE db_key = ?",
                Integer.class,
                dbKey
        );
        return count != null ? count : 0;
    }

    public void unpinAllForDb(String dbKey, Instant updatedAt) {
        jdbcTemplate.update(
                "UPDATE ui_template SET pinned = FALSE, updated_at = ? WHERE db_key = ? AND pinned = TRUE",
                Timestamp.from(updatedAt),
                dbKey
        );
    }

    public int setPinned(UUID id, boolean pinned, Instant updatedAt) {
        return jdbcTemplate.update(
                "UPDATE ui_template SET pinned = ?, updated_at = ? WHERE id = ?",
                pinned,
                Timestamp.from(updatedAt),
                id
        );
    }

    public int deleteById(UUID id) {
        return jdbcTemplate.update("DELETE FROM ui_template WHERE id = ?", id);
    }

    public List<TemplateSqlQueryRecord> findQueriesByTemplateId(UUID templateId) {
        return jdbcTemplate.query(
                """
                SELECT template_id, query_key, db_key, sql_text, title
                FROM template_sql_query
                WHERE template_id = ?
                ORDER BY query_key ASC
                """,
                (rs, rowNum) -> new TemplateSqlQueryRecord(
                        rs.getObject("template_id", UUID.class),
                        rs.getString("query_key"),
                        rs.getString("db_key"),
                        rs.getString("sql_text"),
                        rs.getString("title")
                ),
                templateId
        );
    }

    public List<TemplateSqlWriteActionRecord> findWritesByTemplateId(UUID templateId) {
        return jdbcTemplate.query(
                """
                SELECT template_id, action_key, db_key, sql_text, param_names
                FROM template_sql_write_action
                WHERE template_id = ?
                ORDER BY action_key ASC
                """,
                (rs, rowNum) -> {
                    String rawParams = rs.getString("param_names");
                    List<String> params = (rawParams == null || rawParams.isBlank())
                            ? List.of()
                            : Arrays.stream(rawParams.split(","))
                                    .map(String::strip)
                                    .filter(s -> !s.isEmpty())
                                    .toList();
                    return new TemplateSqlWriteActionRecord(
                            rs.getObject("template_id", UUID.class),
                            rs.getString("action_key"),
                            rs.getString("db_key"),
                            rs.getString("sql_text"),
                            params
                    );
                },
                templateId
        );
    }

    public void deleteAllInBatch() {
        jdbcTemplate.update("DELETE FROM ui_template");
    }

    private UiTemplateRecord mapTemplate(ResultSet rs, int rowNum) throws SQLException {
        return new UiTemplateRecord(
                rs.getObject("id", UUID.class),
                rs.getString("db_key"),
                rs.getString("name"),
                rs.getString("name_normalized"),
                rs.getString("document"),
                rs.getString("initial_state"),
                rs.getBoolean("pinned"),
                rs.getObject("source_session_id", UUID.class),
                rs.getObject("source_message_id", UUID.class),
                rs.getLong("source_revision"),
                rs.getString("client_request_id"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
        );
    }
}
