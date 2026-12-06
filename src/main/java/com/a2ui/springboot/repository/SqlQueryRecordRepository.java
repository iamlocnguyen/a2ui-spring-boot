package com.a2ui.springboot.repository;

import com.a2ui.springboot.entity.SqlQueryRecord;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * JDBC-backed persistence for server-owned SQL query records (keeps JPA metamodel strictly chat-only).
 */
@Repository
public class SqlQueryRecordRepository {

    private final JdbcTemplate jdbcTemplate;

    public SqlQueryRecordRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public SqlQueryRecord saveAndFlush(SqlQueryRecord record) {
        jdbcTemplate.update(
                """
                INSERT INTO sql_query (surface_message_id, query_key, db_key, session_id, sql_text, title, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (surface_message_id, query_key) DO NOTHING
                """,
                record.surfaceMessageId(),
                record.queryKey(),
                record.dbKey(),
                record.sessionId(),
                record.sqlText(),
                record.title(),
                Timestamp.from(record.createdAt())
        );
        return record;
    }

    public Optional<SqlQueryRecord> findBySurfaceMessageIdAndSessionId(UUID surfaceMessageId, UUID sessionId) {
        return findBySurfaceMessageIdAndSessionIdAndQueryKey(surfaceMessageId, sessionId, "q1");
    }

    public Optional<SqlQueryRecord> findBySurfaceMessageIdAndSessionIdAndQueryKey(
            UUID surfaceMessageId,
            UUID sessionId,
            String queryKey
    ) {
        List<SqlQueryRecord> rows = jdbcTemplate.query(
                """
                SELECT surface_message_id, query_key, db_key, session_id, sql_text, title, created_at
                FROM sql_query
                WHERE surface_message_id = ? AND session_id = ? AND query_key = ?
                """,
                (rs, rowNum) -> new SqlQueryRecord(
                        rs.getObject("surface_message_id", UUID.class),
                        rs.getString("query_key"),
                        rs.getObject("session_id", UUID.class),
                        rs.getString("sql_text"),
                        rs.getString("title"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("db_key")
                ),
                surfaceMessageId,
                sessionId,
                queryKey
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<SqlQueryRecord> findAllBySurfaceMessageIdAndSessionId(UUID surfaceMessageId, UUID sessionId) {
        return jdbcTemplate.query(
                """
                SELECT surface_message_id, query_key, db_key, session_id, sql_text, title, created_at
                FROM sql_query
                WHERE surface_message_id = ? AND session_id = ?
                ORDER BY query_key ASC
                """,
                (rs, rowNum) -> new SqlQueryRecord(
                        rs.getObject("surface_message_id", UUID.class),
                        rs.getString("query_key"),
                        rs.getObject("session_id", UUID.class),
                        rs.getString("sql_text"),
                        rs.getString("title"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getString("db_key")
                ),
                surfaceMessageId,
                sessionId
        );
    }

    public void deleteAllInBatch() {
        jdbcTemplate.update("DELETE FROM sql_query");
    }
}
