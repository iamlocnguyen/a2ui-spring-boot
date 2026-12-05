package com.a2ui.springboot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.a2ui.springboot.dto.SchemaSnapshot;
import com.a2ui.springboot.dto.SchemaSnapshot.ColumnInfo;
import com.a2ui.springboot.dto.SchemaSnapshot.TableInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.PlatformTransactionManager;

class SchemaIntrospectionServiceTest {

    @Test
    void hasZeroHardcodedTableNamesAndHandlesEmptyLargeAndFailingSchemas() throws Exception {
        String introspectionSrc = Files.readString(Path.of(
                "src/main/java/com/a2ui/springboot/service/SchemaIntrospectionService.java"
        ));
        String promptBuilderSrc = Files.readString(Path.of(
                "src/main/java/com/a2ui/springboot/service/A2uiPromptBuilder.java"
        ));
        for (String tableName : List.of("chat_session", "chat_message", "ui_surface", "a2ui_log")) {
            assertThat(introspectionSrc).doesNotContain(tableName);
            assertThat(promptBuilderSrc).doesNotContain(tableName);
        }

        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PlatformTransactionManager txMgr = mock(PlatformTransactionManager.class);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);

        SchemaIntrospectionService service = new SchemaIntrospectionService(
                jdbc, txMgr, fixedClock, "public", 60, 450, "flyway_", "password,secret,api_key,token"
        );

        // Empty schema renders empty summary & prompt omits queries protocol
        SchemaSnapshot empty = new SchemaSnapshot(List.of(), fixedClock.instant());
        assertThat(service.formatForPrompt(empty, "anything")).isEmpty();
        A2uiPromptBuilder builder = new A2uiPromptBuilder(new A2uiCatalog(List.of()));
        String compactNoSchema = builder.buildCompactPrompt(empty, "");
        assertThat(compactNoSchema).doesNotContain("\"queries\"").contains("No database tables are available");

        // Large 120-table schema stays within 450-char budget and ranks matching table first
        List<TableInfo> manyTables = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            manyTables.add(new TableInfo(
                    "tbl_" + i,
                    List.of(new ColumnInfo("id", "uuid", false, null), new ColumnInfo("name", "text", true, null)),
                    0
            ));
        }
        manyTables.add(new TableInfo(
                "invoice_orders",
                List.of(
                        new ColumnInfo("id", "uuid", false, null),
                        new ColumnInfo("total_amount", "num", false, null),
                        new ColumnInfo("customer_id", "uuid", false, "customers.id")
                ),
                2
        ));
        SchemaSnapshot large = new SchemaSnapshot(manyTables, fixedClock.instant());
        String formatted = service.formatForPrompt(large, "Show invoice_orders total_amount", 450);
        assertThat(formatted.length()).isLessThanOrEqualTo(450);
        assertThat(formatted).startsWith("invoice_orders(id:uuid, total_amount:num, customer_id:uuid->customers.id)");
        assertThat(formatted).contains("other tables:");

        // DB introspection failure degrades cleanly without crashing
        doThrow(new RuntimeException("DB unavailable"))
                .when(jdbc)
                .query(anyString(), any(RowCallbackHandler.class), anyString());
        SchemaSnapshot degraded = service.getSnapshot();
        assertThat(degraded.isEmpty()).isTrue();
        verify(jdbc, times(1)).query(anyString(), any(RowCallbackHandler.class), anyString());
    }
}
