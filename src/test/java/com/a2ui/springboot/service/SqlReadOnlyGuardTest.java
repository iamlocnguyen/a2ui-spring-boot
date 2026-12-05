package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.entity.SqlConstraints;
import java.util.List;
import org.junit.jupiter.api.Test;

class SqlReadOnlyGuardTest {

    @Test
    void allowsValidReadOnlySelectAndWithQueriesIncludingSafeLiterals() {
        assertThat(SqlReadOnlyGuard.validateReadOnlySelect("  SELECT id, title FROM chat_session;  "))
                .isEqualTo("SELECT id, title FROM chat_session");

        String cte = "WITH counts AS (SELECT session_id, COUNT(*) AS cnt FROM chat_message GROUP BY session_id) "
                + "SELECT c.session_id, c.cnt FROM counts c ORDER BY c.cnt DESC";
        assertThat(SqlReadOnlyGuard.validateReadOnlySelect(cte)).isEqualTo(cte);

        // Keywords inside single-quoted string literals must be allowed
        String literalSql = "SELECT id FROM chat_session WHERE title <> 'drop; -- /* insert */'";
        assertThat(SqlReadOnlyGuard.validateReadOnlySelect(literalSql)).isEqualTo(literalSql);
    }

    @Test
    void rejectsS1EmptyBlankUnterminatedAndNonSelectInputs() {
        for (String bad : List.of("", "   ", ";", "   ;  ", "WITH x AS (SELECT 1) ", "SHOW TABLES", "EXPLAIN SELECT 1")) {
            assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect(bad))
                    .isInstanceOf(InvalidSqlQueryException.class);
        }
        assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect(null))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect("SELECT 'unterminated"))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect("SELECT \"unterminated FROM chat_session"))
                .isInstanceOf(InvalidSqlQueryException.class);
    }

    @Test
    void enforcesS2LengthAndNullByteBounds() {
        String prefix = "SELECT '";
        String exactMax = prefix + "a".repeat(SqlConstraints.MAX_SQL_LENGTH - prefix.length() - 1) + "'";
        assertThat(exactMax.length()).isEqualTo(SqlConstraints.MAX_SQL_LENGTH);
        assertThat(SqlReadOnlyGuard.validateReadOnlySelect(exactMax)).isEqualTo(exactMax);

        String overMax = exactMax + " ";
        // Stripped is still <= 2000; test actual stripped > 2000
        String overMaxNonBlank = prefix + "a".repeat(SqlConstraints.MAX_SQL_LENGTH - prefix.length()) + "'";
        assertThat(overMaxNonBlank.length()).isEqualTo(SqlConstraints.MAX_SQL_LENGTH + 1);
        assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect(overMaxNonBlank))
                .isInstanceOf(InvalidSqlQueryException.class);

        assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect("SELECT 1\u0000"))
                .isInstanceOf(InvalidSqlQueryException.class);
    }

    @Test
    void blocksS3InjectionStackedStatementsCommentsDmlDdlAndSystemCatalogs() {
        List<String> attacks = List.of(
                "SELECT 1; DROP TABLE chat_session",
                "SELECT 1 -- comment",
                "SELECT /* comment */ 1",
                "SELECT $$hello$$",
                "INSERT INTO chat_session(id, title, status) VALUES ('00000000-0000-0000-0000-000000000001', 'x', 'OPEN')",
                "UPDATE chat_session SET status = 'CLOSED'",
                "DELETE FROM chat_session",
                "DROP TABLE chat_session",
                "ALTER TABLE chat_session ADD COLUMN x text",
                "CREATE TABLE evil(x int)",
                "TRUNCATE TABLE chat_message",
                "COPY chat_session TO '/tmp/out.csv'",
                "DO $$ BEGIN PERFORM 1; END $$",
                "SELECT * INTO temp_copy FROM chat_session",
                "WITH d AS (DELETE FROM chat_session RETURNING *) SELECT * FROM d",
                "SELECT pg_sleep(10)",
                "SELECT pg_read_file('/etc/passwd')",
                "SELECT pg_terminate_backend(123)",
                "SELECT * FROM dblink('conn', 'SELECT 1') AS t(x int)",
                "SELECT * FROM pg_shadow",
                "SELECT * FROM pg_authid",
                "SELECT * FROM pg_roles",
                "SELECT * FROM \"pg_user\"",
                "SELECT * FROM pg_catalog.pg_tables",
                "SELECT * FROM information_schema.tables"
        );

        for (String sql : attacks) {
            assertThatThrownBy(() -> SqlReadOnlyGuard.validateReadOnlySelect(sql))
                    .as("Expected rejection for: " + sql)
                    .isInstanceOf(InvalidSqlQueryException.class);
        }
    }
}
