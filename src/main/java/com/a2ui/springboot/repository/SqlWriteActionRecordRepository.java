package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.SqlWriteActionRecord;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JDBC-backed persistence for server-owned parameterized write action templates.
 */
@Repository
public class SqlWriteActionRecordRepository {

    private final JdbcTemplate jdbcTemplate;

    public SqlWriteActionRecordRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public SqlWriteActionRecord saveAndFlush(SqlWriteActionRecord record) {
        String joinedParams = String.join(",", record.paramNames());
        jdbcTemplate.update(
                """
                INSERT INTO sql_write_action (surface_message_id, action_key, db_key, session_id, sql_text, param_names, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (surface_message_id, action_key) DO NOTHING
                """,
                record.surfaceMessageId(),
                record.actionKey(),
                record.dbKey(),
                record.sessionId(),
                record.sqlText(),
                joinedParams,
                Timestamp.from(record.createdAt())
        );
        return record;
    }

    public Optional<SqlWriteActionRecord> findBySurfaceMessageIdAndSessionIdAndActionKey(
            UUID surfaceMessageId,
            UUID sessionId,
            String actionKey
    ) {
        List<SqlWriteActionRecord> rows = jdbcTemplate.query(
                """
                SELECT surface_message_id, action_key, db_key, session_id, sql_text, param_names, created_at
                FROM sql_write_action
                WHERE surface_message_id = ? AND session_id = ? AND action_key = ?
                """,
                (rs, rowNum) -> {
                    String rawParams = rs.getString("param_names");
                    List<String> params = (rawParams == null || rawParams.isBlank())
                            ? List.of()
                            : Arrays.stream(rawParams.split(","))
                                    .map(String::strip)
                                    .filter(s -> !s.isEmpty())
                                    .toList();
                    return new SqlWriteActionRecord(
                            rs.getObject("surface_message_id", UUID.class),
                            rs.getString("action_key"),
                            rs.getObject("session_id", UUID.class),
                            rs.getString("db_key"),
                            rs.getString("sql_text"),
                            params,
                            rs.getTimestamp("created_at").toInstant()
                    );
                },
                surfaceMessageId,
                sessionId,
                actionKey
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<SqlWriteActionRecord> findAllBySurfaceMessageIdAndSessionId(UUID surfaceMessageId, UUID sessionId) {
        return jdbcTemplate.query(
                """
                SELECT surface_message_id, action_key, db_key, session_id, sql_text, param_names, created_at
                FROM sql_write_action
                WHERE surface_message_id = ? AND session_id = ?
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
                    return new SqlWriteActionRecord(
                            rs.getObject("surface_message_id", UUID.class),
                            rs.getString("action_key"),
                            rs.getObject("session_id", UUID.class),
                            rs.getString("db_key"),
                            rs.getString("sql_text"),
                            params,
                            rs.getTimestamp("created_at").toInstant()
                    );
                },
                surfaceMessageId,
                sessionId
        );
    }

    public void deleteAllInBatch() {
        jdbcTemplate.update("DELETE FROM sql_write_action");
    }
}
