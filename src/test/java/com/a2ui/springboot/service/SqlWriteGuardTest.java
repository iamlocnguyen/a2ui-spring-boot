package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.dto.SchemaSnapshot.ColumnInfo;
import com.a2ui.springboot.dto.SchemaSnapshot.TableInfo;
import com.a2ui.springboot.service.SqlWriteGuard.ValidatedWrite;
import com.a2ui.springboot.service.SqlWriteGuard.WriteKind;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class SqlWriteGuardTest {

    private static final SchemaSnapshot HR_SCHEMA = new SchemaSnapshot(
            List.of(new TableInfo(
                    "employee_records",
                    List.of(
                            new ColumnInfo("employee_code", "str", false, null),
                            new ColumnInfo("full_name", "str", false, null),
                            new ColumnInfo("employment_status", "str", false, null)
                    ),
                    0
            )),
            Instant.parse("2026-12-06T00:00:00Z")
    );

    @Test
    void acceptsValidParameterizedInsertUpdateDelete() {
        ValidatedWrite del = SqlWriteGuard.validateWriteDml(
                "DELETE FROM employee_records WHERE employee_code = :employee_code;",
                HR_SCHEMA
        );
        assertThat(del.kind()).isEqualTo(WriteKind.DELETE);
        assertThat(del.targetTable()).isEqualTo("employee_records");
        assertThat(del.paramNames()).containsExactly("employee_code");
        assertThat(del.normalizedSql()).doesNotEndWith(";");

        ValidatedWrite upd = SqlWriteGuard.validateWriteDml(
                "UPDATE employee_records SET employment_status = :status WHERE employee_code = :employee_code",
                HR_SCHEMA
        );
        assertThat(upd.kind()).isEqualTo(WriteKind.UPDATE);
        assertThat(upd.paramNames()).containsExactly("status", "employee_code");

        ValidatedWrite ins = SqlWriteGuard.validateWriteDml(
                "INSERT INTO employee_records (employee_code, full_name, employment_status) VALUES (:employee_code, :full_name, 'ACTIVE')",
                HR_SCHEMA
        );
        assertThat(ins.kind()).isEqualTo(WriteKind.INSERT);
        assertThat(ins.paramNames()).containsExactly("employee_code", "full_name");

        // Dynamic NOT NULL check: omitting required non-default column fails with repair hint
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml(
                "INSERT INTO employee_records (employee_code, full_name) VALUES (:employee_code, :full_name)",
                HR_SCHEMA
        ))
                .isInstanceOf(InvalidSqlQueryException.class)
                .hasMessageContaining("employment_status");
    }

    @Test
    void rejectsDdlCommentsMultiStatementsTautologiesAndUnknownTables() {
        // S1/S2: blank, null, or SELECT
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml(null, HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("   ", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("SELECT * FROM employee_records", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);

        // S6/S8: missing WHERE or tautology WHERE
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DELETE FROM employee_records", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("UPDATE employee_records SET full_name = 'x'", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DELETE FROM employee_records WHERE 1=1", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DELETE FROM employee_records WHERE TRUE", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);

        // S8: DDL, comments, multi-statement, dollar-quote, unknown table
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DROP TABLE employee_records", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("TRUNCATE TABLE employee_records", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DELETE FROM employee_records WHERE employee_code = :c -- comment", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DELETE FROM employee_records WHERE employee_code = 'a'; DROP TABLE employee_records", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
        assertThatThrownBy(() -> SqlWriteGuard.validateWriteDml("DELETE FROM retail_orders WHERE order_code = :order_code", HR_SCHEMA))
                .isInstanceOf(InvalidSqlQueryException.class);
    }
}
